# sj-lab-admin

SJ-LAB 플랫폼 **관리자 페이지 조회 API** 서비스입니다.

흩어져 있던 운영 상태(마이크로서비스 가동 현황, 회원 활동, 공개 API 사용량, 공공데이터 배치 적재 현황)를 한 화면에서 조회할 수 있도록 집계하는 **읽기 전용** Spring Boot 서비스입니다.

## 기술 스택

- Java 17 · Spring Boot 3.3.2 · Spring Cloud 2023.0.3 (Netflix Eureka Client)
- MyBatis 3.0.3 · PostgreSQL (HikariCP, `readOnly=true`)
- Maven (`mvnw` / `mvnw.cmd`) · Docker (`eclipse-temurin:17-jdk-alpine`)

## 주요 기능

| 엔드포인트 | 권한 | 역할 |
|---|---|---|
| `GET /admin/status` | 공개 | 서비스 기동 · DB 연결 · 관리자 판정 기준 확인 |
| `GET /admin/me` | 로그인 | 로그인 계정 확인 및 관리자 권한 판정 |
| `GET /admin/overview` | 로그인 | 5개 영역 핵심 지표 종합 요약 |
| `GET /admin/services` | 로그인 | Eureka 등록 서비스 목록 및 인스턴스별 HTTP 응답 시간 측정 |
| `GET /admin/members` | 로그인 | `member` 스키마 기준 회원 활동 요약 및 최근 활동 내역 |
| `GET /admin/openapi?days=14` | 로그인 | `api` 스키마 기준 API 키 · 일별 호출량 · API별 응답시간/오류율 |
| `GET /admin/batches` | 로그인 | `estate` · `map` · `qfield` 수집 표별 건수 및 최근 적재 시각 |
| `GET /admin/visits?days=14` | 로그인 | 사이트 접속 현황 (접속 · 방문자 · 사이트별. 폰 비율 · 로그인 화면 본 수 값도 오지만 화면은 쓰지 않음) |
| `POST /admin/visits` | 선택 | 사이트를 열 때 화면이 보내는 접속 기록. 로그인 화면만 출입증 없이 받고 늘 204 |

## 관리자 판정

**QFieldCloud 조직(Organizations)에서 admin 역할인 계정**(조직 소유자 포함)만 관리자입니다(2026-12-18, 전에는 환경변수 `ADMIN_USERNAMES` 목록).
로그인 서버(`sj-lab-authserver`)가 로그인할 때 QFieldCloud 에 직접 확인해 출입증에 담고, 이 서비스는 `GET /auth/me` 의 `qfc_org_admin` 만 봅니다.
그래서 이 서비스에는 계정 목록 설정이 없고, 역할을 바꾸면 **다시 로그인한 뒤** 반영됩니다.

## 둘러보기 모드 (포트폴리오 공개)

관리자가 아닌 로그인 계정(체험용 계정 포함)도 화면을 볼 수 있습니다(2026-12-18). 대신 서버가 응답을 가려서 줍니다(`masked: true`).

| 화면 | 그대로 보여 줌 | 가림 |
|---|---|---|
| 종합 · 배치 상태 | 전부 | 없음 |
| 서비스 상태 | 서비스 이름 · 상태 · 응답 시간 · 인스턴스 수 | 내부 주소 · 포트 · 인스턴스 ID |
| 회원 현황 | 회원 수 · 활동 건수 · 활동 종류 · 시각 | 아이디("회원 01" 꼴) · 활동 대상 단지 · 관심 단지의 동 |
| API 사용량 | 호출량 · API별 순위 · 오류율 · 한도 | 키 주인 · 키 앞자리 · 키 이름 |

새로 고침(`refresh=true`)은 관리자만 할 수 있습니다. 로그인하지 않으면 `401` 입니다.

## 접속 기록 (2026-12-18)

다섯 사이트(허브 · 지도 · 임장 노트 · API 센터 · 관리자)와 로그인 화면이 열릴 때 한 번씩 `POST /admin/visits` 로 알리고, 이 서비스가 `stats.site_visit` 에 쌓습니다.

- 이 서비스는 원래 조회 전용입니다. 접속 기록 표 하나에만 INSERT 하는 작은 연결을 따로 두었고, 조회 연결은 그대로 읽기 전용입니다.
- 로그인한 사람은 아이디와 IP 를, 로그인 화면만 본 사람은 IP 를 남깁니다(`sj-lab/db/stats/stats_site_visit_identity.sql` 실행 뒤). 저절로 지우지 않고 화면에서 지우는 기능도 없습니다(지울 일이 있으면 DB 담당자가 지웁니다).
- 일반계정(둘러보기)에는 아이디를 "회원 01" 꼴로, IP 를 앞 두 마디만 보여 줍니다.
- 방문자 수는 그날만 쓰는 무작위 값(메모리)과 섞은 SHA-256 값으로 셉니다. 그래서 방문자는 하루 단위이고 기간 값은 일별 방문자의 합입니다.
- 로그인 화면은 폼이 실제로 보일 때만 셉니다. 이미 로그인해 있어 바로 넘어간 경우는 세지 않습니다.
- 표 생성 스크립트는 `sj-lab/db/stats/stats_site_visit.sql` 입니다. 표가 없으면 기록은 조용히 버려지고 접속 현황은 "표 없음" 으로 보입니다.

## 환경변수

| 변수 | 필수 | 설명 |
|---|---|---|
| `ADMIN_DB_URL` | 선택 | PostgreSQL JDBC URL (없어도 기동하며 서비스 상태판은 동작) |
| `ADMIN_DB_USERNAME` | 선택 | DB 계정 (운영은 `openapi-db-credentials` Secret 공유) |
| `ADMIN_DB_PASSWORD` | 선택 | DB 비밀번호 |
| `ADMIN_DB_POOL_SIZE` | 선택 | 커넥션 풀 크기 (기본 6) |
| `ADMIN_AUTH_BASE_URL` | 선택 | 인증 서버 주소 (기본 `http://SJ-LAB-AUTHSERVER`) |

## 로컬 빌드 및 실행

```powershell
# 빌드 및 테스트
.\mvnw.cmd clean package

# 로컬 실행 (Eureka localhost:8761 등록, 포트 8130)
java -jar target\sj-lab-admin.jar --spring.profiles.active=local --server.port=8130
```

통합 실행은 총괄 저장소(`sj-lab`)의 `scripts\local-stack.ps1 start` 를 사용합니다.

## 현재 한계

- 조회 전용이며, 회원 차단·키 강제 폐기·배치 수동 실행 같은 쓰기 기능은 포함하지 않습니다.
- 운영 DB 공유 계정(`openapi_svc`)에 `qfield` 스키마 조회 권한이 없으면 현장 시설물 항목은 "권한 없음"으로 표시됩니다.
