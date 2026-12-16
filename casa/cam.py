import socket, sys
def orden(l):
    s = socket.create_connection(("127.0.0.1", 8091), timeout=5); s.sendall((l + "\n").encode())
    r = s.makefile().readline().strip(); s.close(); return r
if __name__ == "__main__": print(orden(" ".join(sys.argv[1:]) or "estado"))
