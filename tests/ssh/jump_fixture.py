"""Two ephemeral SSH servers: the relay only forwards TCP, the destination checks the same key."""
import base64
import hashlib
from pathlib import Path
import select
import shlex
import socket
import subprocess
import threading
import time
import paramiko

relay_key = paramiko.Ed25519Key.from_private_key_file("relay-host")
destination_key = paramiko.Ed25519Key.from_private_key_file("destination-host")
public_key = Path("client.pub").read_text().split()[1]
auth_attempts = []
window_sizes = []
logs_lock = threading.Lock()

def pin(key):
    return "SHA256:" + base64.b64encode(hashlib.sha256(key.asbytes()).digest()).decode().rstrip("=")

def listen():
    listener = socket.socket()
    listener.bind(("127.0.0.1", 0))
    listener.listen()
    return listener

relay_listener, destination_listener = listen(), listen()
destination_port = destination_listener.getsockname()[1]
Path("ssh-config").write_text(f"Host jetson-agx\n    HostName 127.0.0.1\n    User fixture\n    Port {destination_port}\n")

class Server(paramiko.ServerInterface):
    def __init__(self, relay):
        self.relay = relay
        self.requests = {}

    def get_allowed_auths(self, username):
        return "publickey"

    def check_auth_publickey(self, username, key):
        if not self.relay:
            with logs_lock:
                auth_attempts.append(username)
        return paramiko.AUTH_SUCCESSFUL if username == "fixture" and key.get_base64() == public_key else paramiko.AUTH_FAILED

    def check_channel_request(self, kind, chanid):
        return paramiko.OPEN_SUCCEEDED if kind == "session" else paramiko.OPEN_FAILED_ADMINISTRATIVELY_PROHIBITED

    def check_channel_direct_tcpip_request(self, chanid, origin, destination):
        if not self.relay or destination != ("127.0.0.1", destination_port):
            return paramiko.OPEN_FAILED_ADMINISTRATIVELY_PROHIBITED
        self.requests[chanid] = ("forward", None)
        return paramiko.OPEN_SUCCEEDED

    def check_channel_pty_request(self, channel, term, width, height, width_pixels, height_pixels, modes):
        return True

    def check_channel_window_change_request(self, channel, width, height, width_pixels, height_pixels):
        if not self.relay:
            with logs_lock:
                window_sizes.append((width, height))
        return True

    def check_channel_exec_request(self, channel, command):
        self.requests[channel.get_id()] = ("exec", command)
        return True

def serve_channel(channel, server):
    with channel:
        for _ in range(150):
            request = server.requests.get(channel.get_id())
            if request:
                break
            time.sleep(.02)
        else:
            return
        kind, command = request
        channel.settimeout(5)
        if kind == "forward":
            with socket.create_connection(("127.0.0.1", destination_port), timeout=5) as dest:
                while not channel.closed:
                    ready, _, _ = select.select([channel, dest], [], [], 1)
                    for source in ready:
                        data = source.recv(65536)
                        if not data:
                            return
                        (dest if source is channel else channel).sendall(data)
            return
        if server.relay:
            if command == b"/bin/sh -s":
                payload = bytearray()
                while data := channel.recv(4096):
                    payload.extend(data)
                assert payload == b"LC_ALL=C exec ssh -G -T -- 'jetson-agx'\n", payload
                output = subprocess.run(["ssh", "-F", "ssh-config", "-G", "-T", "--", "jetson-agx"],
                                        check=True, capture_output=True, timeout=5)
                channel.sendall(output.stdout)
                channel.send_exit_status(0)
                return
            assert command == b"local-fixture", command
            channel.sendall(b"local ready")
        else:
            shell, option, program = shlex.split(command.decode())
            assert (shell, option) == ("/bin/sh", "-c"), command
            assert shlex.split(program.splitlines()[-1])[-5:] == [
                "--session", "default", "terminal", "attach", "term_selected"
            ], command
            channel.sendall(b"\x1b[?2026h\x1b[2Jdestination ready\x1b[?2026l")
        while not channel.closed:
            try:
                data = channel.recv(4096)
            except TimeoutError:
                continue
            if not data:
                break
            channel.sendall(data)

def accept_transport(client, key, relay):
    transport = paramiko.Transport(client)
    try:
        transport.add_server_key(key)
        server = Server(relay)
        try:
            transport.start_server(server=server)
        except paramiko.SSHException:
            # The client aborts key exchange for the unknown and mismatched destination pins.
            return
        while transport.is_active():
            channel = transport.accept(1)
            if channel is not None:
                threading.Thread(target=serve_channel, args=(channel, server), daemon=True).start()
    finally:
        transport.close()

def serve(listener, key, relay):
    while True:
        client, _ = listener.accept()
        threading.Thread(target=accept_transport, args=(client, key, relay), daemon=True).start()

for listener, key, relay in ((relay_listener, relay_key, True), (destination_listener, destination_key, False)):
    threading.Thread(target=serve, args=(listener, key, relay), daemon=True).start()
Path("jump-info").write_text(f"{relay_listener.getsockname()[1]}\n{pin(relay_key)}\n{destination_port}\n{pin(destination_key)}\n")
while not Path("jump-done").exists():
    time.sleep(.05)
with logs_lock:
    assert "untrusted" not in auth_attempts, auth_attempts
    assert "reject" in auth_attempts and "fixture" in auth_attempts, auth_attempts
    assert (104, 33) in window_sizes, window_sizes
print("Relay and destination SSH authentication assertions passed.")
