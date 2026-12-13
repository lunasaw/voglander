"""Observe every connection to the loopback mock boundary before TLS, without reading requests."""
import socket
with socket.socket(socket.AF_INET,socket.SOCK_STREAM) as listener:
    listener.bind(('127.0.0.1',443))
    listener.listen()
    print('ready',flush=True)
    while True:
        connection,_=listener.accept()
        with connection:
            print('connection',flush=True)
