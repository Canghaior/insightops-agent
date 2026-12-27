"""Optional Windows notification area icon. All Tk callbacks go through the event queue."""
from threading import Thread


def start(events, show, pause, close):
    import pystray
    from PIL import Image, ImageDraw

    def post(fn):
        return lambda icon, item: events.put((lambda _: fn(), None))

    image = Image.new("RGBA", (64, 64))
    pen = ImageDraw.Draw(image)
    pen.rounded_rectangle((1, 1, 62, 62), 14, fill="#095f74")
    pen.line([(15, 18), (30, 32), (15, 46)], fill="white", width=6)
    pen.line((32, 45, 50, 45), fill="#78f9d1", width=6)
    menu = pystray.Menu(pystray.MenuItem("打开工作台", post(show), default=True),
                        pystray.MenuItem("暂停当前工程任务", post(pause)),
                        pystray.MenuItem("退出", post(close)))
    icon = pystray.Icon("InsightOps", image, "InsightOps Desktop", menu)
    def setup(active):
        active.visible = True
        events.put((lambda _: active.on_ready(), None))
    icon.on_ready = lambda: None
    def run():
        try:
            icon.run(setup=setup)
        finally:
            events.put((lambda _: show(), None))
    Thread(target=run, daemon=True).start()
    return icon
