"""Entry point for the standalone Windows build."""
import os
import sys
import tkinter as tk

from scripts.remote_executor.desktop import Desktop


def main():
    os.umask(0o077)
    root = tk.Tk()
    if "--self-test" in sys.argv:
        root.withdraw()
        app = Desktop(root)
        app.local_form()
        root.update()
        root.destroy()
        return
    Desktop(root)
    root.mainloop()


if __name__ == "__main__":
    main()
