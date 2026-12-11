"""Build 32-pixel browser atlas cells with libpng's portable simplified read API."""
import ctypes as C
from ctypes.util import find_library


class Image(C.Structure):
    _fields_ = [('opaque',C.c_void_p),('version',C.c_uint32),('width',C.c_uint32),
                ('height',C.c_uint32),('format',C.c_uint32),('flags',C.c_uint32),
                ('colormap_entries',C.c_uint32),('warning_or_error',C.c_uint32),('message',C.c_char*64)]


def sprite_reader():
    library=find_library('png16')
    if not library:return None
    png=C.CDLL(library)
    png.png_image_begin_read_from_memory.argtypes=[C.POINTER(Image),C.c_void_p,C.c_size_t]
    png.png_image_finish_read.argtypes=[C.POINTER(Image),C.c_void_p,C.c_void_p,C.c_int32,C.c_void_p]
    png.png_image_free.argtypes=[C.POINTER(Image)]
    def read(raw):
        img=Image(version=1)
        try:
            if not png.png_image_begin_read_from_memory(C.byref(img),raw,len(raw)):raise ValueError(bytes(img.message))
            w,h=img.width,img.height
            if w*h>64*1024*1024:raise ValueError('Sprite exceeds image size limit')
            img.format=3  # PNG_FORMAT_RGBA
            out=C.create_string_buffer(w*h*4)
            if not png.png_image_finish_read(C.byref(img),None,out,0,None):raise ValueError(bytes(img.message))
            pixels=memoryview(out).cast('B')
            result=bytearray(32*32*4)
            for y in range(32):
                row=((2*y+1)*min(h,w)-1)//64*w
                for x in range(32):
                    src=4*(row+((2*x+1)*w-1)//64)
                    offset=4*(y*32+x)
                    result[offset:offset+4]=pixels[src:src+4]
            return result
        finally:
            png.png_image_free(C.byref(img))
    return read
