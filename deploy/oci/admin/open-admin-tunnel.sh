#!/usr/bin/env bash
# OCI prod 관리자 페이지(#461)를 이 Mac의 http://localhost:8081/admin/ 로 연다.
#
# 관리자 connector는 api 컨테이너 안의 127.0.0.1:8081에만 열린다(외부·nginx·docker 네트워크에서 닿지 않음).
# 이 스크립트는 로컬 8081에서 연결을 받을 때마다 SSH(Tailscale, 관리자 기기만 22번 허용)로 host에 들어가
# 활성 색 api 컨테이너의 네트워크 namespace 안에서 127.0.0.1:8081로 잇는다(nsenter -n + nc).
# 브라우저가 보내는 Host(localhost:8081)와 connector port(8081)가 그대로라 앱의 Host·포트·CSRF 가드를 바꾸지 않는다.
#
# 필요: tailscale CLI, python3, ~/.ssh/laimory-oci(LAIMORY_OCI_SSH_KEY로 변경 가능), host의 sudo·nsenter·nc.
# 활성 색은 시작할 때 nginx upstream 파일에서 한 번 읽는다. 사용 중 배포로 색이 바뀌면 Ctrl+C 후 다시 실행한다.
set -euo pipefail

KEY="${LAIMORY_OCI_SSH_KEY:-$HOME/.ssh/laimory-oci}"
NODE="${LAIMORY_OCI_TAILSCALE_NODE:-laimory-prod-was-01}"
LOCAL_PORT=8081

fail() { echo "error: $*" >&2; exit 1; }

command -v tailscale >/dev/null || fail "tailscale CLI가 없다"
command -v python3 >/dev/null || fail "python3가 없다"
[ -r "$KEY" ] || fail "SSH 키를 읽을 수 없다: $KEY"

HOST_IP=$(tailscale status | awk -v n="$NODE" '$2 == n {print $1}')
[ -n "$HOST_IP" ] || fail "Tailscale에서 $NODE 를 찾지 못했다(tailscale status 확인)"

SSH=(ssh -o BatchMode=yes -o ConnectTimeout=10
     -o ControlMaster=auto -o "ControlPath=$HOME/.ssh/cm-laimory-admin-%C" -o ControlPersist=300
     -i "$KEY" "ubuntu@${HOST_IP}")

# 활성 색 = upstream에서 down이 아닌 api 서버(정확히 하나여야 한다)
UPSTREAM=$("${SSH[@]}" cat /opt/laimory/nginx/upstream/api.conf)
COLORS=$(printf '%s\n' "$UPSTREAM" | grep -E 'server api-(blue|green):8080' | grep -v ' down;' \
         | sed -E 's/.*server api-(blue|green):8080.*/\1/' || true)
[ "$(printf '%s\n' "$COLORS" | grep -c .)" -eq 1 ] || fail "활성 api 색을 하나로 정하지 못했다: '${COLORS}'"
COLOR="$COLORS"

PID=$("${SSH[@]}" "sudo docker inspect -f '{{.State.Pid}}' laimory-api-${COLOR}-1")
[[ "$PID" =~ ^[1-9][0-9]*$ ]] || fail "laimory-api-${COLOR}-1 이 실행 중이 아니다"

"${SSH[@]}" "sudo nsenter -t ${PID} -n nc -z -w 3 127.0.0.1 8081" 2>/dev/null \
  || fail "api-${COLOR} 컨테이너에서 관리자 포트가 꺼져 있다(host api.env의 APP_ADMIN_PORT=8081 + 컨테이너 재생성 필요)"

echo "활성 색: api-${COLOR}"
exec python3 - "$LOCAL_PORT" "${SSH[@]}" sudo nsenter -t "$PID" -n nc 127.0.0.1 8081 <<'PY'
import socket
import subprocess
import sys
import threading

port = int(sys.argv[1])
bridge = sys.argv[2:]

server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
try:
    server.bind(("127.0.0.1", port))
except OSError as error:
    sys.exit(f"error: localhost:{port} 를 열 수 없다({error}). 다른 터널이 떠 있는지 확인한다")
server.listen(32)
print(f"http://localhost:{port}/admin/ 로 접속한다. 끝나면 브라우저를 닫고 Ctrl+C.", flush=True)


def handle(conn):
    proc = subprocess.Popen(bridge, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                            stderr=subprocess.DEVNULL, bufsize=0)

    def upstream():
        try:
            while True:
                data = conn.recv(65536)
                if not data:
                    break
                proc.stdin.write(data)
        except OSError:
            pass
        finally:
            # 브라우저가 연결을 닫으면 host 쪽 다리도 끝낸다(서버 keep-alive 만료를 기다리지 않는다)
            proc.kill()

    threading.Thread(target=upstream, daemon=True).start()
    try:
        while True:
            data = proc.stdout.read(65536)
            if not data:
                break
            conn.sendall(data)
    except OSError:
        pass
    finally:
        conn.close()
        proc.kill()


try:
    while True:
        client, _ = server.accept()
        threading.Thread(target=handle, args=(client,), daemon=True).start()
except KeyboardInterrupt:
    print("\n종료", flush=True)
PY
