"""Entry point for the standalone Windows build."""
import os
import sys
import tkinter as tk

from scripts.remote_executor.desktop import Desktop


def main():
    os.umask(0o077)
    root = tk.Tk()
    if "--self-test" in sys.argv:
        import pystray
        from PIL import Image, ImageDraw
        root.withdraw()
        app = Desktop(root)
        app.local_form()
        app.form()
        app.agent_form()
        assert app.tool.get() == "pytest"
        root.update()
        root.destroy()
        return
    app = Desktop(root)
    if "--tray" in sys.argv:
        root.after(100, app.background)
    root.mainloop()


if __name__ == "__main__":
    main()
