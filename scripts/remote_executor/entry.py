"""Entry point for the standalone Windows build."""
import os
import sys
import tkinter as tk


def main():
    # Keep application imports inside the frozen self-test error handler.
    from scripts.remote_executor.desktop import Desktop

    os.umask(0o077)
    root = tk.Tk()
    if "--self-test" in sys.argv:
        import pystray
        from PIL import Image, ImageDraw
        from scripts.remote_executor.environment import DOCKERFILE
        from scripts.remote_executor.frontend import BROWSER_SCRIPT
        assert BROWSER_SCRIPT.is_file()
        assert DOCKERFILE.is_file()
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
    if "--self-test" in sys.argv and getattr(sys, "frozen", False):
        try:
            main()
        except Exception:
            from pathlib import Path
            import traceback
            Path(sys.executable).with_suffix(".self-test.log").write_text(traceback.format_exc(), encoding="utf8")
            sys.exit(1)
    else:
        main()
