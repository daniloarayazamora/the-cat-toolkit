import base64, socket, sys
def orden(l, timeout=5):
    s = socket.create_connection(("127.0.0.1", 8091), timeout=timeout); s.sendall((l + "\n").encode())
    r = s.makefile().readline().strip(); s.close(); return r
if __name__ == "__main__":
    a = sys.argv[1:]
    # python cam.py actualizar ruta.apk → la app se instala sola (es dueña del dispositivo; misma llave de firma)
    if a[:1] == ["actualizar"]: print(orden("actualizar " + base64.b64encode(open(a[1], "rb").read()).decode(), 60))
    else: print(orden(" ".join(a) or "estado"))
