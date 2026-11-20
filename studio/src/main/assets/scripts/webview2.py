"""Ends WebView2 helper processes that outlive their browser process."""
import os
import signal
import threading
import time


def orphan_webview(procs=None):
    """WebView2 helpers (--type=gpu-process, renderer...) whose browser process is gone. Studio's WebView2
    browser exits after the start page or sign-in but its GPU process stayed, holding 618 MB of a 6 GB
    POCO F1 that a large place needed. PROCS: [(pid, cmdline)], read from /proc when None."""
    if procs is None:
        procs = []
        for entry in os.listdir('/proc'):
            if entry.isdigit():
                try:
                    with open('/proc/%s/cmdline' % entry, 'rb') as f:
                        procs.append((int(entry), f.read().replace(b'\0', b' ').decode(errors='replace')))
                except OSError:
                    continue
    webview = [(pid, cmd) for pid, cmd in procs if 'msedgewebview2.exe' in cmd]
    if any('--type=' not in cmd for _, cmd in webview):
        return []
    return [pid for pid, _ in webview]


WEBVIEW_CHECK = [0.0]


def reap_webview():
    if time.monotonic() < WEBVIEW_CHECK[0]:
        return
    WEBVIEW_CHECK[0] = time.monotonic() + 10
    for pid in orphan_webview():
        try:
            os.kill(pid, signal.SIGKILL)
            print('[studio-droid] ended WebView2 helper %d (its browser had exited)' % pid, flush=True)
        except OSError:
            pass


def start_reaper(every=10.0):
    """reap_webview on a thread of its own: its scan reads every process's cmdline (~700 through PRoot), and on
    fill.py's main loop that held up its look at the screen every 10 s."""
    def run():
        while True:
            time.sleep(every)
            try:
                reap_webview()
            except Exception as error:   # never let one bad scan end the thread
                print('[studio-droid] WebView2 reaper: %s' % error, flush=True)
    thread = threading.Thread(target=run, name='webview2 reaper', daemon=True)
    thread.start()
    return thread
