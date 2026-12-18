# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

sj-lab 저장소를 넘나드는 작업의 총괄 기준 저장소는 `C:\developer\workspace\sj-lab` 입니다.
전체 구조·API 계약은 그 저장소의 `docs/system-architecture.md`, 로컬 포트·기동 순서는
`docs/dev-environment.md` 를 따릅니다.

## 이 서비스의 역할

SJ-LAB 플랫폼 **관리자 페이지 조회 전용 API** 입니다. Spring Boot 3.3.2 / Java 17 / MyBatis 3.0.3
구성으로 `sj-lab-estate` 와 같은 스펙을 따릅니다. Eureka 에 `SJ-LAB-ADMIN` 으로 등록되고
게이트웨이가 `/admin/**` 를 넘겨 줍니다. 화면은 `sj-lab-admin-web`(React) 입니다.

```
sj-lab-admin-web → 게이트웨이 /admin/** → 이 서비스 → Eureka (서비스 상태)
                                                    → PostgreSQL (읽기 전용: member / api / estate / map / qfield)
```

## 빌드 및 실행

```
mvnw.cmd clean package                                        # target/sj-lab-admin.jar
mvnw.cmd spring-boot:run -Dspring-boot.run.profiles=local     # local 프로파일 필수(Eureka localhost:8761)
java -jar target\sj-lab-admin.jar --spring.profiles.active=local --server.port=8130
mvnw.cmd test                                                 # 스모크 + 권한 판정 단위 테스트
```

총괄 저장소의 `scripts\local-stack.ps1` 이 이 서비스를 **8130 포트**로 함께 띄웁니다.

## 반드시 지킬 것

- **조회 전용입니다.** `AdminDataSourceConfig` 가 커넥션을 `readOnly=true` 로 엽니다. 쓰기 기능을 넣기 전에는 반드시 사용자 확인을 받을 것.
- **관리자는 QFieldCloud 조직(Organizations)에서 admin 역할인 계정입니다**(2026-12-18 사용자 지정, 조직 소유자 포함).
  - 판정 값은 로그인 서버가 로그인할 때 확인해 JWT 에 담은 `qfc_org_admin` 이고, `AuthClient` 가 `GET /auth/me` 로 받아 온다(60초 캐시). **이 서비스에 계정 목록 설정을 다시 만들지 말 것** — 전에는 `ADMIN_USERNAMES`(쿠버네티스 Secret `admin-credentials`)였는데 사용자가 "쿠버에서 설정하는 게 아니라 QFieldCloud 권한으로" 바꾸라고 했다.
  - 값이 없으면(로그인 서버가 옛 판 · 바뀌기 전에 받은 출입증) **관리자 아님**으로 읽는다. 문을 여는 쪽으로 넘겨짚지 않는다. 그래서 배포는 로그인 서버가 먼저다.
  - 관리자가 아닌 로그인 계정은 `403 FORBIDDEN`. 메시지에 "다시 로그인" 안내가 들어 있다(역할은 로그인할 때 정해진다).
  - `GET /admin/status` 는 Jenkins Verify 용으로 인증 없이 200 응답하되, 관리자 계정명 등 민감 정보는 절대 포함하지 않는다(판정 기준 `admin_source` 만 알린다).
- **DB 접속 정보가 없어도 서비스는 떠야 합니다.** `DataSourceAutoConfiguration` 을 제외해 `ADMIN_DB_URL` 이 비어 있어도 기동되고 `/admin/status` 와 `/admin/services` 가 동작한다.
- **표가 없거나 권한이 없어도 502 로 무너지지 않습니다.** `to_regclass` 로 표 존재 여부를 먼저 본 뒤 `has_table_privilege(current_user, ..., 'SELECT')` 를 확인한다(없는 표에 바로 `has_table_privilege` 를 부르면 오류).
- **민감 컬럼은 SQL 에서 아예 조회하지 않습니다.**
  - `member.estate_kakao`: `refresh_token`, `access_token`, `kakao_user_id` 제외
  - `api.openapi_api_key`: `key_hash` 제외
- **대용량 실거래 표(`estate.apt_trade`, `estate.apt_rent`)에서 `count(*)` 나 전체 `max(created_at)` 을 실행하지 말 것.** 건수는 `pg_class.reltuples` 추정치, 최신 적재 시각은 최신 `(deal_year, deal_month)` 파티션 범위에서만 조회한다.
- **응답 계약**: 오류는 `{"detail": {"code", "message"}}`, JSON 키는 DB 컬럼명·snake_case (`sj-lab-estate` 와 동일).

## 엔드포인트

| 경로 | 인증 | 설명 |
|---|---|---|
| `GET /admin/status` | 없음 | 서비스 가동·DB 준비·관리자 판정 기준(`admin_source`) (Verify 용) |
| `GET /admin/me` | 로그인 | 로그인 계정명 및 관리자 여부 (`is_admin`, `admin_source`) |
| `GET /admin/overview?refresh=` | 관리자 | 서비스 · 회원 · OpenAPI · 배치 핵심 요약 |
| `GET /admin/services?refresh=` | 관리자 | Eureka 등록 서비스 및 HTTP 응답 점검 (15초 캐시) |
| `GET /admin/members` | 관리자 | 회원 활동 요약 · 회원별 집계 · 최근 활동 20건 |
| `GET /admin/openapi?days=14` | 관리자 | OpenAPI 키 요약 · 일별 호출량 · API별 순위 · 키 목록 |
| `GET /admin/batches?refresh=` | 관리자 | 수집 표별 건수 · 최신 적재 시각 · 상태 (60초 캐시) |

## README 유지 규칙

기능·API·환경변수·배포 방식이 바뀌면 같은 작업에서 `README.md` 도 함께 갱신한다.
