"""Generate MyReader's synthetic offline QA pack; never reads a user's library.

Optional authoring tools: Pillow, reportlab, python-docx, FFmpeg with libx264/AAC,
and Noto Sans CJK SC. Normal app builds use the checked-in output, not this script.
"""
from __future__ import annotations

import argparse
import hashlib
import io
import json
import math
from pathlib import Path
import random
import subprocess
import zipfile

from docx import Document
from docx.oxml.ns import qn
from docx.shared import Inches, Pt
from PIL import Image, ImageDraw, ImageFont
from reportlab.lib.utils import ImageReader
from reportlab.pdfgen import canvas

HERE = Path(__file__).resolve().parent
OUT = HERE / "assets" / "myreader-demo"
INK = "#243733"
PAPER = "#F6F0DA"
WIDTH, HEIGHT, PAGES = 1440, 2160, 48
WAVES = (
    ("#EADEAE", "#D9985A", "#89A599", "#406F67", "#223F40"),
    ("#D2E4D0", "#F3C677", "#86A9A0", "#547E72", "#294C46"),
    ("#EAC9BC", "#EAA45E", "#9D8397", "#646C92", "#433C59"),
    ("#DBE4D2", "#ED9275", "#7C9F81", "#516C59", "#32493E"),
    ("#E5D5B8", "#CE865A", "#A7A286", "#687C81", "#414E62"),
    ("#F3D7BE", "#DC8667", "#9A9BA7", "#557784", "#353F57"),
)
PLACES = ("桥下的回声", "河口新塔", "旧木船", "沿岸的苇草", "时钟与码头", "最后一盏灯")
BANDS = (
    ("晨雾越过石阶，船还没有靠岸。", "风从北边吹来，吹开了水面。", "我在桥下记了一笔。"),
    ("往东走的时候，看见新塔亮起。", "河道拐弯，我们跟着水走。", "灯亮以后才有人说话。"),
    ("木船的漆少了一角。", "有人沿着船身擦掉昨夜的水。", "远处传来两声短笛。"),
    ("芦苇摇得很轻，像把秘密留给岸。", "脚印让潮水一点一点抹去。", "水鸟停在对岸，等风。"),
    ("码头的钟总比手表慢一点。", "船靠岸后，时间又开始走动。", "我把这一刻夹进书页。"),
    ("最后一盏灯亮了，不再有人过桥。", "我们在水边说再见。", "第二天，还是沿这条河走。"),
)
PACK = (
    ("river-video", "01-river-motion.mp4", "河面航标（18 秒视频）", "VIDEO"),
    ("river-document", "02-river-log.docx", "河岸观察记录（Word 文档）", "WORD"),
    ("river-novel", "03-river-walk.txt", "沿着河流去散步（小说）", "NOVEL"),
    ("river-comic", "04-river-comic.cbz", "漂流小札（6 页漫画）", "COMIC"),
    ("river-image-pdf", "05-river-comic-48.pdf", "沿河图记（48 页高清 PDF 漫画）", "PDF"),
)


def font(path: Path, size: int):
    return ImageFont.truetype(str(path), size, index=2 if path.suffix.lower() == ".ttc" else 0)


def art(draw, bounds, palette, seed, variant):
    x, y, w, h = bounds
    sky, sun, hill, water, dark = palette
    r = random.Random(seed)
    draw.rectangle((x,y,x+w-1,y+h-1),fill=sky)
    sx, sy = x+int(w*r.uniform(.22,.78)), y+int(h*r.uniform(.15,.34))
    rad=int(h*r.uniform(.09,.16))
    draw.ellipse((sx-rad,sy-rad,sx+rad,sy+rad), fill=sun)
    for k,col in enumerate((hill,water,dark)):
        baseline= .42+k*.16
        pts=[(x+i*w//40, y+int(h*(baseline+.08*math.sin(i/5+r.random()/2+variant+k)+.028*math.sin(i/2)))) for i in range(41)]
        draw.polygon(pts+[(x+w,y+h),(x,y+h)],fill=col)
    # Original fine linework makes high zoom legibility observable.
    for i in range(17):
        xx=r.randrange(x+12,x+w-20)
        yy=r.randrange(y+h*2//3,y+h-12)
        ln=min(r.randrange(w//15,w//5),x+w-xx-10)
        draw.line((xx,yy,xx+ln,yy),fill=hill,width=2+(i%3))
    bx=x+int(w*(.12+.129*(variant%6))); by=y+int(h*(.68-.016*(variant%4)))
    mast=int(h*.22)
    draw.polygon([(bx,by),(bx+100,by),(bx+76,by+13),(bx+20,by+13)],fill=PAPER)
    draw.line((bx+40,by,bx+40,by-mast),fill=INK,width=5)
    draw.polygon([(bx+45,by-mast+4),(bx+45,by-7),(bx+91,by-7)],fill=PAPER)
    for j in range(12):
        px=x+int((j+.4)*w/12)+r.randrange(-14,15)
        height=r.randrange(int(h*.06),int(h*.21))
        if (j+variant)%4==0:
            q=y+h-6
            draw.line((px,q,px+10,q-height),fill=hill,width=4)
            for t in range(4):
                yy=q-height+7+t*12
                draw.line((px+9,yy,px+20+(t%2)*13,yy-9),fill=hill,width=3)
    draw.rectangle((x,y,x+w-1,y+h-1),outline=INK,width=4)


def comic_page(n: int, font_path: Path):
    img=Image.new("RGB",(WIDTH,HEIGHT),PAPER)
    d=ImageDraw.Draw(img)
    sequence, page = divmod(n-1,8)
    palette=WAVES[sequence]
    d.rectangle((72,77,1368,82),fill=INK)
    d.text((72,112),"MYREADER SAMPLE  /  "+f"0{sequence+1}",font=font(font_path,36),fill=palette[4])
    d.text((72,181),PLACES[sequence],font=font(font_path,82),fill=INK)
    d.text((1348,194),f"{n:02d} / {PAGES}",font=font(font_path,47),fill=INK,anchor="ra")
    boxes=((72,308,1296,618),(72,959,632,581),(736,959,632,581),(72,1573,1296,407))
    for k,box in enumerate(boxes):
        art(d,box,palette,seed=31991+n*451+k*219,variant=page*3+k)
    for x,y,line in [(115,828,BANDS[sequence][0]),(95,1468,BANDS[sequence][1][:12]),(760,1468,BANDS[sequence][2]),(116,1910,f"沿河行记  /  {n:02d}")]:
        face=font(font_path,40)
        d.rounded_rectangle((x-11,y-6,x+d.textlength(line,font=face)+20,y+60),radius=11,fill=PAPER)
        d.text((x,y),line,font=face,fill=INK)
    d.line((72,2024,1368,2024),fill=INK,width=3)
    d.text((72,2057),"原创新绘样例 · 无需联网",font=font(font_path,32),fill=INK)
    d.text((1368,2057),f"P{n:02d}",font=font(font_path,32),fill=INK,anchor="ra")
    return img


def jpeg(image, quality):
    stream=io.BytesIO()
    image.save(stream,"JPEG",quality=quality,optimize=True,progressive=False,subsampling=2)
    return stream.getvalue()


def make_pdf_and_comic(font_path: Path):
    pdf=canvas.Canvas(str(OUT/PACK[4][1]),pagesize=(480,720),pageCompression=1,invariant=1)
    pdf.setTitle("沿河图记：48 页高清样例")
    pdf.setAuthor("MyReader synthetic QA")
    with zipfile.ZipFile(OUT/PACK[3][1],"w",compression=zipfile.ZIP_STORED) as cbz:
        for n in range(1,PAGES+1):
            img=comic_page(n,font_path)
            pdf.drawImage(ImageReader(io.BytesIO(jpeg(img,75))),0,0,width=480,height=720)
            pdf.showPage()
            if (n-1)%8==0:
                small=img.resize((900,1350),Image.Resampling.LANCZOS)
                info=zipfile.ZipInfo(f"{1+(n-1)//8:03d}.jpg",date_time=(2026,1,1,0,0,0))
                cbz.writestr(info,jpeg(small,83))
    pdf.save()


def make_docx():
    d=Document()
    d.core_properties.title="河岸观察记录"
    d.core_properties.author="MyReader synthetic QA"
    normal=d.styles["Normal"]
    normal.font.name="Times New Roman"
    normal._element.get_or_add_rPr().rFonts.set(qn("w:eastAsia"),"等线")
    normal.font.size=Pt(12)
    normal.paragraph_format.space_after=Pt(7)
    for p in d.sections:
        p.left_margin=p.right_margin=p.top_margin=p.bottom_margin=Inches(1)
    d.add_heading("河岸观察记录",0)
    d.add_paragraph("这是一份原创离线测试文档。可以试着查找「木桩」，选择一段文字，退出后重新打开。")
    d.add_heading("清晨",1)
    d.add_paragraph("桥北的石阶上还留着昨夜的水，桥南先被阳光照到。岸边的木桩只露出一截，水纹从那里分成两道。")
    d.add_heading("午后",1)
    d.add_paragraph("渡船靠岸。船上的红色标记在浪里忽明忽暗，站在高处才能看见码头另一侧的芦苇。")
    d.add_heading("黄昏",1)
    d.add_paragraph("天边的光收得很快。河面不再反射桥梁的轮廓，却把第五盏路灯照得格外清楚。")
    d.add_page_break()
    d.add_heading("次日复查",1)
    d.add_paragraph("沿相同路线返回。找到「木桩」后，记下此时的水位，再与第一天比较。")
    d.add_paragraph("记录结束。重新打开文档，检查上次位置是否仍然可读。")
    d.save(OUT/PACK[1][1])


def make_novel():
    chapters = (
      ("沿河的第一步","天刚亮，我们从第一座桥往东走。石阶上有细小的水纹。江宁把新本子翻到第一页，只写了两个字：河岸。"),
      ("旧木船还在岸边","木船是前一晚回来的。船头有一小块剥落的绿漆，露出有些发白的木纹。许青蹲下来，指出船舷上的另一个记号。"),
      ("桥下的回声","河水记得的，比岸上的路牌更多。桥上一辆车过去，回声留在桥下，像水面起了一片看不见的涟漪。"),
      ("潮水退去以后","桥头的孩子被叫回去吃饭，留在滩上的几枚脚印渐渐变浅。屋檐下的猫踱出半步，又回到原位。"),
      ("去对岸看看","渡轮还没有来。我们隔着水说话，却听不清对方的句尾。桥下的人抬头看了很久，灯突然亮了。"),
      ("最后一盏灯","当最后一盏灯亮起来，码头已经听不见说话声。许青在本子里画下灯和船，两根线交在一起，像还没说完的话。"),
    )
    motifs=("木桩","台阶","灯影","窗户","芦苇","桥洞","纸页","石墙","窄巷","渡口","钟声","电线")
    tail=(
     "风停了一会儿，水还在向前。我们站着不动，等另一边的街巷醒来。",
     "沿河向前时，身后的脚步听起来更重。许青看了表，其实才过去几分钟。",
     "记下地点以后，他把笔放回口袋。天还亮着，足够在回家前多走一段。",
    )
    lines=["沿着河流去散步","原创离线测试故事",""]
    for i,(title,intro) in enumerate(chapters,1):
        lines.extend((f"第{i}章 {title}","",intro,""))
        for j in range(28):
            name=motifs[(i+j)%len(motifs)]
            lines.extend((f"　　走到第{j+1}个停留点，他注意到岸边的{name}。"+tail[(i+j)%len(tail)],""))
    (OUT/PACK[2][1]).write_text("\n".join(lines),encoding="utf-8")


def make_video(font_path, ffmpeg):
    w,h,fps,duration=640,360,24,18
    heading=font(font_path,32); label=font(font_path,16); clock=font(font_path,46)
    args=[ffmpeg,"-nostdin","-hide_banner","-loglevel","error","-y",
          "-f","rawvideo","-pixel_format","rgb24","-video_size",f"{w}x{h}","-framerate",str(fps),"-i","pipe:0",
          "-f","lavfi","-i",f"sine=frequency=330:sample_rate=44100:duration={duration}",
          "-map","0:v:0","-map","1:a:0","-c:v","libx264","-preset","fast","-crf","24","-pix_fmt","yuv420p",
          "-g",str(fps*2),"-keyint_min",str(fps*2),"-sc_threshold","0","-c:a","aac","-b:a","48k",
          "-af","volume=0.11,afade=t=in:d=1,afade=t=out:st=17:d=1","-shortest","-movflags","+faststart",str(OUT/PACK[0][1])]
    with subprocess.Popen(args,stdin=subprocess.PIPE) as ff:
        assert ff.stdin is not None
        for n in range(fps*duration):
            t=n/fps; seg=min(2,int(t//6)); sky,sun,hill,water,dark=WAVES[seg*2]
            im=Image.new("RGB",(w,h),sky); d=ImageDraw.Draw(im)
            d.ellipse((456,59,505,108),fill=sun)
            d.polygon([(0,190),(119,136),(218,174),(344,144),(503,171),(639,124),(640,360),(0,360)],fill=hill)
            d.rectangle((0,211,w,h),fill=water)
            for i in range(17):
                xx=int((i*83+9*t)%w); yy=229+(i*23)%111
                d.line((xx,yy,min(w,xx+28+i%5*8),yy),fill=hill,width=2)
            x=int(51+26*t); y=int(255+3*math.sin(t*2))
            d.polygon([(x,y),(x+92,y),(x+73,y+13),(x+18,y+13)],fill=dark)
            d.line((x+35,y,x+35,y-70),fill=dark,width=3)
            d.polygon([(x+39,y-69),(x+39,y-4),(x+75,y-4)],fill=PAPER)
            d.rounded_rectangle((20,20,290,106),radius=10,fill=PAPER)
            d.text((34,29),"河面航标",font=heading,fill=INK)
            d.text((34,78),("01 清晨","02 午后","03 黄昏")[seg]+"  /  离线播放样例",font=label,fill=INK)
            d.rounded_rectangle((472,23,620,89),radius=10,fill=PAPER)
            d.text((546,25),f"00:{int(t):02d}",font=clock,fill=INK,anchor="ma")
            d.rectangle((20,337,620,342),fill=hill)
            d.rectangle((20,337,20+int(600*(n+1)/(fps*duration)),342),fill=PAPER)
            ff.stdin.write(im.tobytes())
        ff.stdin.close()
        if ff.wait():
            raise RuntimeError("FFmpeg did not create the MP4")


def main():
    ap=argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--font",type=Path,default=Path("/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc"))
    ap.add_argument("--ffmpeg",default="ffmpeg")
    ns=ap.parse_args()
    OUT.mkdir(parents=True,exist_ok=True)
    make_pdf_and_comic(ns.font)
    make_docx()
    make_novel()
    make_video(ns.font,ns.ffmpeg)
    manifest=[]
    for asset_id,name,title,kind in PACK:
        data=(OUT/name).read_bytes()
        manifest.append(dict(id=asset_id,name=name,title=title,kind=kind,bytes=len(data),sha256=hashlib.sha256(data).hexdigest()))
    (OUT/"manifest.json").write_text(json.dumps({"revision":1,"items":manifest},ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
    print(json.dumps(manifest,ensure_ascii=False,indent=2))


if __name__=="__main__":
    main()

