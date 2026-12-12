"""OS-specific file publication, advisory locks and worker lifetime for the map host."""
import os
import signal
import subprocess
import time


def exclusive(file,wait=False):
    if os.name!='nt':
        import fcntl
        fcntl.flock(file,fcntl.LOCK_EX | (0 if wait else fcntl.LOCK_NB))
        return
    import msvcrt
    # Lock beyond EOF so the marker can still be read through the same handle.
    pos=file.tell()
    try:
        file.seek(2**30)
        while True:
            try:
                msvcrt.locking(file.fileno(),msvcrt.LK_NBLCK,1)
                return
            except PermissionError:
                if not wait:raise
                time.sleep(.1)
    finally:
        file.seek(pos)


def replace(source,target):
    # Windows readers can briefly deny deletion of a published manifest.
    for attempt in range(21):
        try:
            source.replace(target)
            return
        except PermissionError:
            if os.name!='nt' or attempt==20:raise
            time.sleep(.05)


def stop_worker(child):
    if os.name=='nt':
        child.terminate()
    else:
        os.killpg(child.pid,signal.SIGTERM)
    try:
        child.wait(timeout=3)
    except subprocess.TimeoutExpired:
        if os.name=='nt':child.kill()
        else:os.killpg(child.pid,signal.SIGKILL)


def limit_processes(limit):
    if os.name!='nt':
        import resource
        current,hard=resource.getrlimit(resource.RLIMIT_AS)
        limit=min(v for v in (limit,current,hard) if v!=resource.RLIM_INFINITY)
        resource.setrlimit(resource.RLIMIT_AS,(limit,limit))
        return
    # Descendants inherit this job. Its only handle stays with the map host,
    # so even an interrupted export cannot leave extraction processes behind.
    import ctypes as c
    from ctypes import wintypes as w
    class Basic(c.Structure):
        _fields_=[('process_time',c.c_longlong),('job_time',c.c_longlong),
                  ('flags',w.DWORD),('min_ws',c.c_size_t),('max_ws',c.c_size_t),
                  ('active',w.DWORD),('affinity',c.c_size_t),('priority',w.DWORD),('schedule',w.DWORD)]
    class Limits(c.Structure):
        _fields_=[('basic',Basic),('io',c.c_ulonglong*6),('process_memory',c.c_size_t),
                  ('job_memory',c.c_size_t),('peak_process',c.c_size_t),('peak_job',c.c_size_t)]
    api=c.WinDLL('kernel32',use_last_error=True)
    api.CreateJobObjectW.restype=w.HANDLE
    api.GetCurrentProcess.restype=w.HANDLE
    api.SetInformationJobObject.argtypes=[w.HANDLE,c.c_int,c.c_void_p,w.DWORD]
    api.AssignProcessToJobObject.argtypes=[w.HANDLE,w.HANDLE]
    job=api.CreateJobObjectW(None,None)
    if not job:raise c.WinError(c.get_last_error())
    info=Limits()
    info.basic.flags=0x2000|0x100  # KILL_ON_JOB_CLOSE | PROCESS_MEMORY
    info.process_memory=limit
    if not api.SetInformationJobObject(job,9,c.byref(info),c.sizeof(info)):
        raise c.WinError(c.get_last_error())
    if not api.AssignProcessToJobObject(job,api.GetCurrentProcess()):
        raise c.WinError(c.get_last_error())
