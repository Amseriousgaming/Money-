import os, io, time, threading
import requests
from PIL import Image
from requests.auth import HTTPBasicAuth, HTTPDigestAuth
from flask import Flask, Response

SRC = os.environ.get("CAM_SRC", "http://127.0.0.1:8080/video")
USER = os.environ.get("CAM_USER", "")
PASS = os.environ.get("CAM_PASS", "")
W = int(os.environ.get("CAM_W", "640"))
Q = int(os.environ.get("CAM_Q", "60"))

ST = {"jpg": None, "n": 0}
SN = {"n": -1, "b": None}
cv = threading.Condition()

def reader():
    while True:
        try:
            auth = HTTPBasicAuth(USER, PASS) if USER else None
            r = requests.get(SRC, stream=True, timeout=(3, 5), auth=auth)
            if r.status_code == 401 and USER and "digest" in r.headers.get("WWW-Authenticate", "").lower():
                r.close()
                r = requests.get(SRC, stream=True, timeout=(3, 5), auth=HTTPDigestAuth(USER, PASS))
            print("Connected, status", r.status_code, SRC)
            if r.status_code != 200:
                r.close()
                time.sleep(2)
                continue
            buf = b""
            t0 = time.time()
            cnt = 0
            for chunk in r.iter_content(4096):
                buf += chunk
                while True:
                    a = buf.find(b"\xff\xd8")
                    if a == -1:
                        if len(buf) > 100000:
                            buf = b""
                        break
                    e = buf.find(b"\xff\xd9", a + 2)
                    if e == -1:
                        if len(buf) > 2000000:
                            buf = b""
                        break
                    ST["jpg"] = buf[a:e + 2]
                    buf = buf[e + 2:]
                    ST["n"] += 1
                    cnt += 1
                    with cv:
                        cv.notify_all()
                    if cnt == 30:
                        print("output", round(30 / (time.time() - t0), 1), "fps")
                        t0 = time.time()
                        cnt = 0
        except Exception as ex:
            print("Source error:", ex)
        print("Reconnecting in 2s...")
        time.sleep(2)

SL = threading.Lock()

def small():
    n = ST["n"]
    j = ST["jpg"]
    if j is None:
        return None
    if SN["n"] != n:
        with SL:
            if SN["n"] != n:
                try:
                    im = Image.open(io.BytesIO(j))
                    if im.width > W:
                        im = im.resize((W, max(1, int(im.height * W / im.width))))
                    o = io.BytesIO()
                    im.convert("RGB").save(o, "JPEG", quality=Q)
                    SN["b"] = o.getvalue()
                except Exception as ex:
                    print("resize error:", ex)
                    SN["b"] = j
                SN["n"] = n
    return SN["b"]

app = Flask("camera_server")

def gen():
    seen = -1
    while True:
        with cv:
            cv.wait_for(lambda: ST["n"] != seen, 3)
        seen = ST["n"]
        if ST["jpg"]:
            yield b"--frame\r\nContent-Type: image/jpeg\r\n\r\n" + ST["jpg"] + b"\r\n"

HDR = {"Access-Control-Allow-Origin": "*", "Cache-Control": "no-store, no-cache, must-revalidate", "Pragma": "no-cache"}

@app.route("/")
def index():
    return "camera server running"

@app.route("/video")
def video():
    return Response(gen(), mimetype="multipart/x-mixed-replace; boundary=frame", headers=HDR)

@app.route("/snap")
def snap():
    b = small()
    if b is None:
        return Response("no frame yet", status=503, headers=HDR)
    return Response(b, mimetype="image/jpeg", headers=HDR)

threading.Thread(target=reader, daemon=True).start()
app.run(host="0.0.0.0", port=5000, threaded=True)
