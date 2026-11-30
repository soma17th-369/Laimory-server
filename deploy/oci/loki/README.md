# OCI 로그 저장소 (Loki + Grafana Cloud PDC)

```text
api·ai·nginx ──docker json-file──▶ alloy ──push──▶ loki(host 디스크, 89일)
                                                     ▲
Grafana Cloud(Explore) ──PDC SSH 터널(바깥으로 나가는 연결)── pdc-agent
```

- 저장: host 디스크의 named volume `loki-data`. 로그는 Grafana Cloud로 보내지 않는다(Cloud는 조회 결과만 본다).
  처리방침 2.0은 Grafana Labs를 "서비스 운영 기록의 조회" 수탁자로 공개하고 있다.
- 보관: 89일(`config.yaml` `retention_period`). 처리방침 "접속 IP 주소 및 서비스 이용 기록 — 수집일로부터 3개월" 안쪽이다.
  compactor가 지운다(주기 10분, 삭제 지연 2시간).
- 출처 구분: Alloy가 줄 내용으로 `service` label을 붙인다.
  - JSON `service`: `laimory` → `api`, `laimory-ai` → `ai`
  - nginx 접근·오류 형식(ModSecurity 포함), ModSecurity 감사 로그 JSON(`{"transaction":…}`) → `nginx`
  - 그 밖(JVM 배너 등) → `other`
  - `level`: api·ai는 소문자 로그 레벨(ai 경고는 Python 표기 `warning`), nginx 오류는 nginx 레벨, nginx 접근 로그는 `access`, 감사 로그는 `audit`
  - 색(blue/green)은 label이 아니다. api·ai 줄의 `version` 필드로 찾는다.
  - IP·userId·path는 label로 만들지 않는다. 줄 본문 필터(`|=`, `| json`)로 찾는다.
- 버리는 줄: nginx 정지 색 resolve 잡음(`could not be resolved`), nginx 자신의 healthcheck(`127.0.0.1` → `/health`, 30초마다)가 남기는 감사 로그, Alloy·Loki·PDC agent 자신의 logfmt 로그
- 과금: 0. Loki는 host 안에 있고, PDC는 Grafana Cloud 무료 등급에서 쓸 수 있다.
- 하루 양: 2026-11-30 실측 원문 약 8MB(잡음 제외). 89일이면 약 0.7GB이고, 압축 후에는 그보다 작다.

## 1. compose 서비스

`/opt/laimory/compose.yml`의 `services:`에 추가한다. 다른 서비스와 `networks:` 정의는 건드리지 않는다.

```yaml
  # 로그 저장소. host 포트 없음 — laimory 네트워크의 alloy·pdc-agent만 3100번에 닿는다.
  loki:
    image: grafana/loki:3.7.11@sha256:4c86f2ad5003304c8da84d29da2279b04eb999d716f8089c88e4fa4a44b0781e
    command: ["-config.file=/etc/loki/config.yaml"]
    volumes:
      - ./loki:/etc/loki:ro
      - loki-data:/loki
    mem_limit: 512m
    restart: unless-stopped
    logging: {driver: json-file, options: {max-size: 10m, max-file: "3"}}
    networks: [laimory]

  # Grafana Cloud가 Loki를 조회하는 통로. 바깥으로 나가는 SSH(22)·HTTPS(443)만 쓰고 인바운드는 없다.
  # token은 명령행 플래그로만 받으므로 파일에서 읽어 넘긴다(compose·docker inspect에 값이 남지 않는다).
  pdc-agent:
    image: grafana/pdc-agent:0.0.69@sha256:32332a5d4605598d091ecaec7f977c2aecf3bdb89fb424328b3062f6c5d40561
    entrypoint: ["/bin/sh", "-c"]
    command:
      - exec /usr/bin/pdc -token "$$(cat /run/secrets/pdc-token)" -cluster "$$PDC_CLUSTER" -gcloud-hosted-grafana-id "$$PDC_HOSTED_GRAFANA_ID" -log.level warn
    env_file: ./pdc.env
    volumes:
      - ./secrets/pdc-token:/run/secrets/pdc-token:ro
    cap_drop: [ALL]
    security_opt: [no-new-privileges:true]
    mem_limit: 128m
    restart: unless-stopped
    logging: {driver: json-file, options: {max-size: 10m, max-file: "3"}}
    networks: [laimory]
```

최상위 `volumes:`에 추가한다(없으면 만든다).

```yaml
volumes:
  loki-data:
  alloy-data:
```

### alloy 서비스 변경 (positions 보존)

로그 전송은 파일을 어디까지 읽었는지(positions)를 `--storage.path`에 남긴다. 지금은 tmpfs라 alloy를 재시작하면
위치를 잊는다. 그러면 정지 중에 쓰인 줄을 놓치거나, 처음부터 다시 읽어 중복이 생긴다. named volume으로 바꾼다.

```yaml
    # 변경 전
    tmpfs:
      - /alloy-data:size=64m
    # 변경 후 (tmpfs 줄을 지우고 volumes에 한 줄 추가)
    volumes:
      - alloy-data:/alloy-data
```

새 named volume은 root 소유 0755로 생겨서, `cap_drop: ALL`인 컨테이너 root도 소유자로서 쓸 수 있다(2026-11-30 로컬 확인).
WAL(지표 전송 버퍼)도 같은 곳에 남는다. 재시작 때 남은 지표를 마저 보낼 뿐이라 해가 없다.

## 2. host 파일 (값은 저장소에 넣지 않는다)

| host 경로 | 권한 | 내용 |
|---|---|---|
| `/opt/laimory/loki/config.yaml` | 0644 | 저장소 `deploy/oci/loki/config.yaml` 사본 |
| `/opt/laimory/alloy/config.alloy` | 0644 | 저장소 `deploy/oci/alloy/config.alloy` 사본(로그 전송 파이프라인 포함) |
| `/opt/laimory/pdc.env` | 0644 | `PDC_CLUSTER=<cluster>`, `PDC_HOSTED_GRAFANA_ID=<숫자 id>`. Grafana Cloud의 PDC 설정 화면에 나온다. 비밀이 아니다 |
| `/opt/laimory/secrets/pdc-token` | 0400, 소유자 uid 30000 | PDC token(`pdc-signing:write`, 개행 없이). 이미지가 uid 30000(pdc)으로 실행된다. 사용자가 대화형 세션에서 직접 쓴다 |

PDC token은 컨테이너 안 `pdc` 프로세스의 명령행에 들어간다. 그래서 host에서 `ps`를 볼 수 있는 사용자는 token을 볼 수 있다.
host의 로그인 사용자는 관리자(`ubuntu`)뿐이다. `deploy` 계정은 forced command라 셸이 없다.

## 3. 설치 순서

```bash
cd /opt/laimory
# 0) 백업
sudo cp compose.yml compose.yml.bak-pre-loki-$(date +%Y%m%d%H%M)
sudo cp alloy/config.alloy alloy/config.alloy.bak-pre-loki-$(date +%Y%m%d%H%M)

# 1) Loki: 설정 검증 후 기동(다른 서비스는 건드리지 않는다)
docker run --rm -v "$PWD/loki:/etc/loki:ro" grafana/loki:3.7.11@sha256:4c86f2ad5003304c8da84d29da2279b04eb999d716f8089c88e4fa4a44b0781e -config.file=/etc/loki/config.yaml -verify-config
docker compose up -d loki

# 2) Alloy: 새 설정 검증 → compose의 alloy를 named volume으로 바꾼 뒤 alloy만 재생성(지표 수집이 수 초 끊긴다)
docker run --rm -v "$PWD/alloy:/etc/alloy:ro" grafana/alloy:v1.22.0@sha256:9acc2529bc1edb7f5b2bd801dd8334ebc80c158e3a9e5526ecd7c9a273d43189 validate /etc/alloy/config.alloy
docker compose up -d --no-deps alloy
docker compose logs --since 5m alloy | grep -iE 'level=(error|warn)' || echo "no errors"
```

첫 기동 때 Alloy는 docker 로그 파일을 처음부터 읽는다(api 100MB×10, 나머지 10MB×3에 남아 있는 과거분).
그 뒤로는 positions를 이어 읽는다. Loki는 30일보다 오래된 줄을 거절한다(`reject_old_samples_max_age`).

수집 확인 (Loki API, host에서)

Loki 이미지에는 셸·wget·curl이 없다. host의 curl을 컨테이너 네트워크에서 실행한다(`nsenter -n`은 네트워크만 컨테이너 것을 쓴다).

```bash
L=$(docker inspect -f '{{.State.Pid}}' laimory-loki-1)
sudo nsenter -t "$L" -n curl -s 'http://127.0.0.1:3100/loki/api/v1/label/service/values'
# 과거분을 바로 보려면 flush한다(querier는 최근 3시간만 ingester에 묻고, 그보다 오래된 줄은 저장된 chunk에서 읽는다)
sudo nsenter -t "$L" -n curl -s -X POST 'http://127.0.0.1:3100/flush'
```
`service`에 `api`·`ai`·`nginx`가 있어야 한다. `count_over_time({service="nginx"} |= "could not be resolved" [1h])`가 0이어야 한다.

## 4. Grafana Cloud 연결

1. Grafana Cloud → Connections → Private data source connect → Add new network. 화면의 token 생성으로
   `pdc-signing:write` token을 만든다. cluster와 hosted Grafana id도 화면에 나온다.
2. host에서 사용자가 직접 token을 쓴다(값을 명령 인자나 채팅에 넣지 않는다).
   ```bash
   sudo install -m 0400 -o 30000 -g 30000 /dev/null /opt/laimory/secrets/pdc-token
   sudo sh -c 'cat > /opt/laimory/secrets/pdc-token'   # 붙여넣고 Ctrl-D (개행 없이)
   ```
   `pdc.env`에 cluster와 id를 쓰고 `docker compose up -d pdc-agent`.
   `docker compose logs pdc-agent`에 연결 성공이 보이고, Cloud 화면의 agent 상태가 connected여야 한다.
3. Connections → Data sources → Loki 추가
   - URL `http://loki:3100`
   - Private data source connect에서 1의 network를 고른다
   - Save & test
4. Explore에서 `{service="api"}`, `{service="nginx", level="access"}`를 조회한다.

경보는 새로 만들지 않는다. ERROR 로그 경보는 Alloy counter(`laimory_app_error_logs_total`)가 이미 맡고 있다.

## rollback

```bash
cd /opt/laimory
docker compose stop pdc-agent loki
sudo cp alloy/config.alloy.bak-pre-loki-<시각> alloy/config.alloy
sudo cp compose.yml.bak-pre-loki-<시각> compose.yml
docker compose up -d --no-deps alloy
```

앱·nginx·mysql은 영향이 없다. 보관된 로그(`loki-data`)와 positions(`alloy-data`) volume 삭제는 별도 승인 후 `docker volume rm`으로 한다.
Grafana Cloud의 data source·PDC network는 화면에서 지운다.
