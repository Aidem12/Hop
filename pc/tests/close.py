"""Closes a window as its button does, which xdotool cannot do without a window manager: close.py WINDOW"""
import ctypes
import sys

Id = ctypes.c_ulong


class Message(ctypes.Structure):
    _fields_ = [("type", ctypes.c_int), ("serial", Id), ("sent", ctypes.c_int), ("display", ctypes.c_void_p), ("window", Id),
                ("kind", Id), ("format", ctypes.c_int), ("data", ctypes.c_long * 5), ("rest", ctypes.c_long * 20)]


x11 = ctypes.CDLL("libX11.so.6")
x11.XOpenDisplay.restype, x11.XInternAtom.restype = ctypes.c_void_p, Id
display, window = ctypes.c_void_p(x11.XOpenDisplay(None)), int(sys.argv[1])
CLIENT_MESSAGE = 33
message = Message(CLIENT_MESSAGE, 0, 1, display, window, x11.XInternAtom(display, b"WM_PROTOCOLS", 0), 32)
message.data[0] = x11.XInternAtom(display, b"WM_DELETE_WINDOW", 0)
x11.XSendEvent(display, Id(window), 0, ctypes.c_long(0), ctypes.byref(message))
x11.XCloseDisplay(display)
