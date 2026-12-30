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

- **새 지도 · 주변시설 레이어(`map.*`)가 추가되면 같은 작업에서 여기도 함께 등록할 것**(2026-12-24 사용자 지정) — `AdminService.MAP_TABLES`, `AdminMapper.xml`(`selectMapTableStats`), `DataBrowseCatalog.java`, `TourMasker.HIDE_IN_DATA`(이름·주소·전화 컬럼 마스킹). 전체 체크리스트는 `sj-lab/docs/layer-add-checklist.md`, 검증은 `python C:\developer\workspace\sj-lab\scripts\check-layer-sync.py`.
- **임장 노트 · 시설물관리에 표 · 매물 종류 · 회원 기록 · AI 색인이 새로 생겨도 같은 작업에서 여기에 넣을 것**(2026-12-24 사용자 지정). 넣는 자리(수집 현황 · 데이터 관리 · 회원 현황 · 외부 연동)와 두지 않기로 한 표는 `sj-lab/docs/feature-sync-checklist.md`, 검증은 `python C:\developer\workspace\sj-lab\scripts\check-feature-sync.py`(표 생성 스크립트의 `estate` · `map` · `member` 표를 이 저장소 코드가 읽는지 본다).
  - **수집 현황에 2026-12-24 더한 것**: 연립다세대 · 단독다가구 실거래 4표, 오피스텔 단지(아파트 단지와 같이 좌표 비율까지 셈), 연립다세대 단지(`reltuples` 추정만. 26만 줄이라 다 세면 5초, 좌표 상태별로 나누면 18초였다), 시설물 내업 기록(`map.facility_office_work`, 사용 중 건수), 비슷한 단지 AI 색인(`AiIndexStatusService`). 합쳐 28줄이다.
  - **AI 색인 줄은 DB 가 아니라 `fast-api-ai` 의 `/fast-api-ai/similar/status` 를 Eureka 로 찾아 읽는다**(`directRestTemplate`, 종류마다 한 줄, 묶음 이름 "AI 분석"). 서버가 없거나 답이 없으면 `UNAVAILABLE` 한 줄이다. 견줄 수 있는 단지 수라 총 적재 행(`total_rows`)에는 더하지 않는다.
  - **같은 서버의 비교 요약(2026-12-28)도 한 줄을 더한다**(`/fast-api-ai/compare/status`, 이름 "비교 요약 · 언어 모델"). 숫자는 오늘 만든 요약 수다. 표에서 뽑은 문장은 모델 없이도 나가므로 모델이 뜨는 중 · 꺼둠이어도 `OK` 이고, 모델이 멈췄을 때(`START_FAILED` · `EXITED` · 파일 없음 · 포트 겹침)만 `ERROR` 다. 그때 화면은 아무 말 없이 표 문장만 보이므로 여기서만 알 수 있다.
  - **데이터 관리에 2026-12-24 더한 것**: `estate.rh_complex` · `rh_trade` · `rh_rent` · `sh_trade` · `sh_rent`, `map.facility_office_work`. 연립다세대 단지는 주소 trgm 인덱스가 없어 주소 검색을 하지 않는다(이름 · 키 · 읍면동만). 이름 검색은 DB 가 식어 있으면 첫 번에 7초가 걸렸다. 내업 기록은 **번호 · 시설물 · 상태 · 날짜 칸만** 읽는다(담당자 · 부서 · 업체 · 계약번호 · 작업 내용 · 비고는 SELECT 에 넣지 않는다). 둘러보기에서 연립다세대 이름(`mhouse_nm`)도 가린다.
  - **회원 현황에 2026-12-24 더한 것**: 임장 사진 · 영상(`member.estate_review_file`, `use_yn='y'` 만, 바이너리 칸은 읽지 않음)과 본 매물(`member.estate_review_listing`, 중개사 이름 · 전화 · 들은 말은 읽지 않음)의 사람별 건수. 표가 없으면 그 숫자만 0 이고 `tables` 에 없음으로 보인다.
  - **회원 현황에 2026-12-30 더한 것**: 임장 보고서 링크 공유(`member.estate_report_share`). 사람별 열려 있는 링크 수와 합계 열람 수(`report_share_count` · `report_share_view_count`)다. **링크 값(`share_token`) · 담은 단지(`items`) · 제목은 읽지 않는다** — 링크 값은 로그인 없이 보고서를 여는 열쇠다.
- **조회 전용입니다.** `AdminDataSourceConfig` 가 커넥션을 `readOnly=true` 로 엽니다. 쓰기 기능을 넣기 전에는 반드시 사용자 확인을 받을 것.
  - **예외는 접속 기록 하나다**(2026-12-18 사용자 확인: "관리자 서버에 접속 기록만 쓰기 허용"). `VisitRecorder` 가 같은 접속 정보로 **작은 쓰기 전용 풀**(`admin-visit-pool`, 최대 2)을 따로 열어 `stats.site_visit` 에 **INSERT 만** 한다. 조회 풀은 그대로 읽기 전용이다. 이 풀로 다른 표에 쓰지 말 것.
  - **아이디 · IP 를 함께 남긴다**(2026-12-18 사용자 지정: "ip와 아이디 모두 남겨줘 90일뒤 지우지말고 지우는건 관리자가 직접"). `username`(로그인한 사람) · `client_ip`(X-Forwarded-For 첫 값) 칸은 `sj-lab/db/stats/stats_site_visit_identity.sql` 이 더한다. 칸이 없으면 예전처럼 익명 값만 적는다(60초마다 다시 본다).
    - **저절로 지우지 않고 화면에서 지우는 기능도 없다**(2026-12-18 사용자 요청: "기록 지우기 기능 없애줘" — 같은 날 만들었다가 없앴다). 이 서비스의 쓰기는 접속 INSERT 하나뿐이다. 지울 일이 있으면 DB 담당자가 `stats_site_visit_identity.sql` 맨 아래 예시 SQL 로 지운다. `DELETE /admin/visits` 는 405 다.
    - **일반계정(둘러보기)에서는 가린다**(`TourMasker.visits`): 아이디는 "회원 01" 꼴(사람별 · 최근 목록이 같은 가명), IP 는 앞 두 마디만(`211.36.*.*`). 새 응답 항목에 아이디 · IP 가 들어가면 이곳도 고칠 것.
    - 방문자 수는 계속 `visitor_key`("그날만 쓰는 무작위 값(메모리) + 계정(로그인 화면은 IP)" 의 SHA-256)로 센다. 아이디 · IP 를 지운 뒤에도 하루 방문자 집계가 남게 하려는 것이다. 무작위 값을 DB 나 설정에 두지 말 것. 서버가 하루 중간에 재시작하면 그날 방문자가 조금 늘 수 있다(받아들인 한계).
    - **운영에서 진짜 접속자 IP 가 들어오는지는 첫 기록으로 확인할 것** — ingress 설정에 따라 모든 줄이 노드 · 내부 주소 하나로 찍힐 수 있다. 그때는 ingress 쪽(실제 IP 넘기기) 설정이 필요하다.
  - `POST /admin/visits` 는 **결과와 상관없이 늘 204** 다. 표가 없거나 DB 가 멈춰도 화면은 오류를 보지 않는다. 로그인 화면(`site=login`)만 출입증 없이 받고, 같은 방문자 1분 30건을 넘으면 버린다.
  - 표 생성은 `sj-lab/db/stats/stats_site_visit.sql`(실행은 DB 담당자). 표가 없으면 기록은 조용히 버려지고 `GET /admin/visits` 가 `ready:false` · `reason:TABLE_MISSING` 이다. 60초마다 다시 보므로 재기동 없이 켜진다.
  - **두 번째 예외는 공지와 OpenAPI 계정 정책이다**(2026-12-22 사용자 요청: "11,12번 먼저 진행해줘" — 후보 11 공지 띄우기 · 12 OpenAPI 키 관리). `ManageStore` 가 **또 하나의 작은 쓰기 풀**(`admin-manage-pool`, 최대 2)을 열고 **새로 만든 표 두 개에만** 쓴다.
    - `admin.site_notice`(`NoticeService`) — 공지 INSERT · UPDATE. **지우지 않는다**(내리기 = `use_yn='n'`). 표 생성 `sj-lab/db/admin/admin_site_notice.sql`.
    - `api.openapi_account_policy`(`KeyPolicyService`) — 계정별 하루 한도 · 정지. 기본값으로 되돌릴 때만 그 줄을 DELETE 한다. 표 생성 `sj-lab/db/api/openapi_account_policy.sql`.
    - **`api.openapi_api_key` 는 건드리지 않는다.** 그 표의 주인은 `sj-lab-openapi` 다. 정책을 키가 아니라 **계정**에 두는 까닭은, 키는 폐기하면 새로 저절로 생기므로 키에 걸어 둔 정지가 폐기 한 번으로 풀리기 때문이다. `sj-lab-openapi` 가 호출마다 이 표를 읽어 403(`API_KEY_SUSPENDED`) · 한도를 정한다.
    - 쓰기 API 는 **관리자만**이다(`requireAdmin`, 둘러보기는 403 `ADMIN_ONLY`). 공지 작성자 이름은 둘러보기에서 "관리자" 로 가리고(`TourMasker.notices`) 정지 사유도 가린다.
    - 표 권한은 **권한마다 따로** 확인한다. `has_table_privilege` 에 `'SELECT,INSERT'` 처럼 여러 개를 주면 **하나만 있어도 참**이라 쓰기 권한이 없는데 켜진다. 없으면 60초마다 다시 본다(스크립트 실행 뒤 재기동 없이 켜진다). 그 전에는 목록이 `ready:false` · `reason:TABLE_MISSING`, 쓰기는 503 이다.
    - 공지 시각은 시간대 없이 오면 **한국 시간**으로 읽고 `timestamptz` 로 담는다(DB 세션 시간대가 UTC 다). 다섯 곳을 모두 고르면 "전체"(`null`)로 담는다. 게시 중인 공지는 한 사이트에 3개까지만 내보낸다.
    - **`GET /admin/notices/active?site=` 는 출입증 없이 받는다**(다섯 사이트의 로그인 확인 코드가 부른다). 30초 담아 두고 `Cache-Control: public, max-age=30` 이다. 어떤 오류에도 빈 목록을 준다. 공지 때문에 사이트가 멈추면 안 된다.
    - DB 오류는 이제 502 `DB_FAILED` 로 답하고 서버 로그에 전체 예외를 남긴다(전에는 `QUERY_FAILED`).
- **관리자는 QFieldCloud 조직(Organizations)에서 admin 역할인 계정입니다**(2026-12-18 사용자 지정, 조직 소유자 포함).
  - 판정 값은 로그인 서버가 로그인할 때 확인해 JWT 에 담은 `qfc_org_admin` 이고, `AuthClient` 가 `GET /auth/me` 로 받아 온다(60초 캐시). **이 서비스에 계정 목록 설정을 다시 만들지 말 것** — 전에는 `ADMIN_USERNAMES`(쿠버네티스 Secret `admin-credentials`)였는데 사용자가 "쿠버에서 설정하는 게 아니라 QFieldCloud 권한으로" 바꾸라고 했다.
  - 값이 없으면(로그인 서버가 옛 판 · 바뀌기 전에 받은 출입증) **관리자 아님**으로 읽는다. 문을 여는 쪽으로 넘겨짚지 않는다. 그래서 배포는 로그인 서버가 먼저다.
  - **관리자가 아닌 로그인 계정은 둘러보기 모드다**(2026-12-18 사용자 지정: "관리자 페이지라 보여주면 안 되긴 하는데 포트폴리오라서 볼 수 있긴 해야"). 데이터 API 가 403 이 아니라 **가린 응답**(`masked: true`)을 준다 — `TourMasker` 가 회원 아이디를 "회원 01" 꼴로, 활동 대상 단지 · 관심 단지의 동 이름 · API 키 앞자리 · 키 이름 · 서비스 내부 주소를 가린다. 숫자 · 차트 · 상태는 그대로다.
    - **가리기는 서버에서 한다.** 화면에서만 가리면 API 를 직접 부를 때 원본이 나간다.
    - **원본 맵을 고치지 말고 복사본을 가린다.** 서비스 상태 · 배치는 캐시를 돌려주므로, 캐시를 고치면 관리자에게도 가린 값이 나간다(`TourMaskerTest` 가 확인한다).
    - **아이디를 해시하지 않는다.** 아이디 후보를 넣어 보면 거꾸로 찾을 수 있다 — 응답 안에서 순서대로 붙이는 가명이다.
    - **새로 고침(`refresh=true`)은 관리자만 한다.** 둘러보기에서는 무시하고 캐시를 준다(서비스 점검 · 수집 현황 계산을 남이 다시 돌리지 않게).
    - **새 응답 항목을 더할 때 사람 · 지역 · 키 · 주소가 들어가면 `TourMasker` 에도 함께 넣을 것.** 빠뜨리면 그대로 공개된다.
    - **데이터 관리(`GET /admin/data/rows`)의 둘러보기 응답은 단지 · 시설명, 주소, 좌표, 전화를 `(가림)` 으로 바꾼다**(`TourMasker.dataRows`). 금액 · 좌표 상태 · 건수는 그대로다.
  - 로그인하지 않으면 `401`. `GET /admin/me` 의 `view_mode` 가 `admin`/`tour` 로 어느 쪽인지 알린다.
  - `GET /admin/status` 는 Jenkins Verify 용으로 인증 없이 200 응답하되, 관리자 계정명 등 민감 정보는 절대 포함하지 않는다(판정 기준 `admin_source` 만 알린다).
- **DB 상태판(`GET /admin/db`, `DbHealthService`, 2026-12-23 사용자 요청: 관리자 후보 1번)은 통계 뷰만 읽습니다.** 표 데이터는 읽지 않습니다.
  - **크기는 `pg_class.relpages` × 블록 크기로 어림합니다.** `pg_total_relation_size` · `pg_database_size` 는 파일을 하나하나 재서 운영 DB(18GB)에서 60초가 넘게 걸렸습니다. 어림값은 실제와 2% 안쪽이었습니다(18.4GB / 18.8GB). 응답에 `estimated:true` 가 붙고 화면은 "어림" 이라고 적습니다. 다시 실제 크기 함수로 바꾸지 말 것.
  - **조각마다 따로 읽습니다**(연결 → 지금 도는 쿼리 → 서버 · 누적 통계 → 표별 크기 → 확장, 조각당 15초). 이 화면은 DB 가 느릴 때 가장 쓸모 있는데, 처음에는 한 번에 읽어 하나가 시간을 넘기자 통째로 실패했습니다(같은 날 실제 발생). 못 읽은 조각은 `failed_parts` 와 경고 한 줄로 알립니다. 서버 정보를 못 읽으면 최대 연결 수를 모르니 비율 · 경고를 내지 않습니다.
  - **다른 계정의 상태 · 쿼리 글은 `pg_read_all_stats` 가 있어야 보입니다.** 없으면 `pg_stat_activity` 의 다른 계정 줄에 계정 · 프로그램 이름만 오고 상태 · 시각 · 쿼리가 비어 옵니다. 그래서 연결 수는 계정별로 다 세고 상태는 `unknown` 으로 묶으며, `activity.scope` 가 `own`/`all` 을 알립니다. 권한 스크립트는 `sj-lab/db/admin/admin_grant_read_all_stats.sql`(실행은 DB 담당자, `openapi_svc` 를 함께 쓰는 공개 API · 임장 노트 서버에도 같이 열린다).
  - 30초 담아 두고(`StaleCache`, 만료 뒤 5분까지 먼저 줌) `AdminWarmup` 이 대시보드와 같은 2분 주기로 다시 읽습니다. 경고 기준(연결 80 · 90%, 캐시 적중률 95%, 1분 넘는 쿼리, 5분 넘게 트랜잭션을 연 채 멈춤, 정리 대기 20% · 1만 줄)은 서버 상수입니다.
  - 둘러보기는 `TourMasker.db` 가 DB 계정 이름을 "계정 01" 꼴로, 프로그램 이름을 종류(`app_kind`: 서버(JDBC) · DB 도구 …)로, 쿼리 글을 `(가림)` 으로 바꿉니다. 프로그램 이름에는 DB 도구에서 연 파일 이름이 붙어 오기 때문입니다.
  - 느린 쿼리 순위는 `pg_stat_statements` 확장이 있어야 해서 지금은 있는지만 알립니다(`slow_query_ready`).
- **실거래 수집 달력(`GET /admin/estate-calendar`, `EstateCalendarService`, 2026-12-23 사용자 요청: 관리자 후보 5번)은 `estate` 의 실거래 표 여덟 개(아파트 · 오피스텔 · 연립다세대 · 단독다가구 × 매매 · 전월세)를 거래 연월마다 셉니다.**
  - **화면을 열 때 세지 않습니다.** 합계 4천만 건이고 DB 가 느리면 인덱스만 읽어도 한 표에 몇 분이 걸립니다(2026-12-23 실측: 아파트 전월세 두 해 치 46MB 에 132초, 아파트 매매 전 기간 4분 넘음). 응답은 늘 마지막으로 센 값이고 못 센 표는 `COUNTING` 입니다.
  - **전 기간은 일주일에 한 번(과 서버가 뜬 직후), 최근 두 해(올해 · 작년)는 3시간마다** 다시 셉니다(`AdminWarmup.keepCalendarWarm`, 기동 1분 뒤 처음). 2년보다 지난 달 숫자는 백필 때만 바뀌고 수집은 하루 몇 번 도는 배치라서입니다(2026-12-23 사용자 결정: 하루 한 번 · 30분마다에서 늘림, 운영 DB 부담). 관리자 서버는 DB 에 쓰지 않아 센 값을 저장해 둘 수 없으므로 **배포 · 재시작 때마다 전 기간을 한 번 셉니다**(지금 DB 로 40분). 표 정리(`sj-lab/db/estate/estate_vacuum_trade.sql`)를 하면 크게 줄어듭니다. 관리자의 새로 고침은 최근 두 해만 다시 셉니다.
  - **이 서비스만의 일꾼(`estate-calendar` 스레드)에서 돕니다.** 다른 탭이 함께 쓰는 `adminRefreshExecutor` 에 넣으면 몇 분 동안 대시보드 · DB 상태판 예열이 멈춥니다. 표마다 따로 세고, 다시 세기가 실패해도 전에 센 값을 지우지 않습니다(`STALE` + 경고). 한도는 전 기간 30분 · 최근 5분입니다.
  - **판단**: 이번 달 · 지난달은 실거래 신고 기한(30일) 안이라 `OPEN`(판단 안 함), 그 앞 달부터 0건이면 `MISSING`, 앞뒤 6달(0건 · 열린 달 빼고) 가운데값의 25% 아래면 `LOW`, 마지막 자료가 열린 두 달 바로 앞 달보다 오래면 `stale`(수집 멈춤). 2022년처럼 천천히 식은 해는 이웃도 같이 낮아 `LOW` 에 걸리지 않습니다(시험으로 확인).
  - 표 이름은 서비스의 목록(`SPECS`)에 박아 두고 질의에 끼워 넣습니다. 사용자 입력은 들어가지 않습니다. 종류를 늘리면 목록과 화면의 `TYPES` 를 함께 고칠 것.
- **시설물 보수 처리 현황(`GET /admin/facility-repairs`, `FacilityRepairService`, 2026-12-23 사용자 요청: 관리자 후보 7번)은 `qfield.facility_total_view` 와 `map.facility_office_work` 를 읽습니다.**
  - **상태 규칙은 지도 서비스(mapservice-rest `qfield-facility.xml`)와 같습니다.** 보수 필요(`repair_required_yn='Y'`) · `use_yn='y'` 시설물마다 가장 최근 내업 기록(`use_yn='y'`, `work_id` 최대)의 상태를 쓰고, 기록이 없으면 `PENDING` 입니다(화면 이름 "미완료" 도 지도 사이트와 같다).
  - **권한이 필요합니다**(`sj-lab/db/admin/admin_grant_facility_read.sql`, 담당자 실행). 통합 뷰는 sj-qfieldsync 가 **DROP 후 다시 만들어** 뷰에 준 권한이 사라지므로 스키마 기본 권한을 함께 겁니다. 뷰를 못 읽으면 `ready:false` + `reason:NO_PRIVILEGE` + `grant_script`, 내업 표만 못 읽으면 `work_ready:false` 로 상태를 모두 미완료로 보이고 경고합니다.
  - **스키마 USAGE 가 없으면 `to_regclass` 가 오류를 냅니다**(null 이 아니다). 그래서 `pg_namespace` → `has_schema_privilege` → `to_regclass` → `has_table_privilege` 순서로 봅니다. 순서를 바꾸면 권한 없음이 `QUERY_FAILED` 로 보입니다(같은 날 실제 발생).
  - **담당자 이름 · 전화 · 메일 칸(`manager_*`, `pic_*`)은 SELECT 하지 않습니다.** 시설명 · 주소는 지도 사이트에서 로그인한 누구나 보는 값이라 둘러보기도 같은 값을 받습니다(`markOnly`).
  - 보수 필요 시설물만 읍면동 경계(`public.g_emd`)와 공간으로 맞춥니다. 경계 도형이 커서 DB 가 바쁠 때 몇 초가 걸리므로 5분 담아 두고 `AdminWarmup` 이 표 목록과 같은 10분 주기로 다시 읽습니다. 목록은 2000건까지(`truncated`).
  - **DB 가 식어 있으면 30초를 넘깁니다**(2026-12-23 권한 실행 직후 실측: 처음 두 번 30초 초과로 실패, 그다음 1초 · 바쁠 때 17초). 그래서 질의 제한을 90초로 둡니다.
  - **다시 읽기가 실패해도 잘 읽은 값을 지우지 않습니다.** `StaleCache` 는 실패 결과(`QUERY_FAILED`)도 그대로 담아 5분 동안 빈 화면이 되므로, 서비스가 마지막으로 잘 읽은 값(`lastGood`)을 들고 있다가 그 값에 "방금 다시 읽기가 실패했습니다" 경고를 맨 앞에 붙이고 `stale:true` 로 줍니다. 잘 읽은 적이 없을 때만 `QUERY_FAILED` 입니다.
  - 집계(상태별 · 현장 상태별 · 시군구별 · 최근 12개월 · 기한 넘김 · 오래 기다린 미완료 14일)는 `summarize` 가 줄 목록으로 냅니다(DB 없이 시험한다).
- **배포 · 가동 현황(`GET /admin/deploys`, `DeployStatusService` + `KubeClient`, 2026-12-23 사용자 요청: 관리자 후보 4번)은 쿠버네티스 API 를 읽습니다.** DB 를 쓰지 않습니다.
  - 서비스(Deployment · StatefulSet, 거기 안 걸린 파드는 app 이름표로 묶음)마다 지금 떠 있는 판(이미지 태그) · 바꾸는 중인 판 · 가동 시간 · 재시작 횟수 · 마지막 종료 이유(OOMKilled 등)와 시각 · 기다리는 이유(CrashLoopBackOff 등) · 메모리 사용량과 한도를 줍니다. 같은 날 운영 노드가 메모리 부족으로 멈추고 이 서버 배포가 몇 번 멈췄는데 관리자 페이지에서 알 길이 없었습니다.
  - **권한은 sj-lab-k8s-manifests 의 `sj-lab-admin/templates/rbac.yaml` 이 줍니다**(전용 서비스 계정 + 자기 네임스페이스 안의 읽기 전용 Role: pods · deployments · statefulsets · metrics.k8s.io pods 의 get · list). Secret · ConfigMap 은 넣지 않았습니다. 출입증은 파드에 붙는 서비스 계정 파일을 부를 때마다 다시 읽습니다(쿠버네티스가 바꿔 씀).
  - **파드 목록에는 환경변수 값까지 함께 옵니다.** 정해 둔 칸만 골라 담고 env 는 응답에 옮기지 않습니다(`DeployStatusServiceTest` 가 확인). 이미지 주소도 저장소 이름과 태그만 떼어 레지스트리 주소를 싣지 않습니다.
  - **클러스터 밖(로컬)이거나 권한이 없으면 Eureka 등록 시각만** 줍니다(`source=eureka`, `reason` = `NOT_IN_CLUSTER` · `NO_PERMISSION` · `API_FAILED`). Deployment · StatefulSet 을 못 읽으면 `failed_parts` 에 적고 파드만으로 묶습니다. metrics-server 가 없으면 `metrics_ready:false` 이고 메모리 사용량만 빕니다.
  - 판단: 배포가 시간 안에 안 끝남(`ProgressDeadlineExceeded`) · 저절로 안 풀리는 기다림 · 준비된 서버 0 · 24시간 안 OOMKilled · 메모리 한도의 95% 이상은 위험, 바꾸는 중 · 24시간 안 다른 재시작 · 85% 이상 · 일부만 준비 · 5분 넘은 Pending · Evicted 는 주의입니다. 메모리 합계 비율은 한도가 있는 서비스끼리만 견줍니다(`memory_used_limited_bytes`).
  - 20초 담아 두고 만료 뒤 5분까지는 먼저 줍니다. 미리 채우지 않습니다(API 네 번, 0.3초 안팎). 둘러보기는 `TourMasker.deploys` 가 노드 이름과 Eureka 인스턴스 이름(내부 주소가 들어 있다)을 가립니다.
- **운영 사이트 점검(`GET /admin/sites`, `SiteCheckService`, 2026-12-23 사용자 요청: 관리자 후보 2번)은 DB 를 쓰지 않습니다.** 다섯 정적 사이트의 첫 화면을 받아 봅니다.
  - **판단은 `sj-lab/scripts/check-prod-sites.ps1` 과 같습니다.** 사이트마다 정해 둔 표식이 본문에 있어야 정상이고, 하위 사이트 주소에 허브 제목(`<title>SJ-LAB</title>`)이 나오면 `HUB_FALLBACK` 입니다(허브 배포가 하위 폴더를 지우면 nginx 폴백 때문에 404 가 아니라 허브가 200 으로 온다). **표식을 바꾸면 두 곳을 함께 고칠 것.** 운영 빌드는 속성 따옴표를 떼므로 `" || "` 로 두 꼴을 함께 받습니다.
  - 스크립트에 없던 세 가지를 더 봅니다. 첫 화면이 부르는 같은 서버의 스크립트 하나(번들 우선)를 `HEAD` 로 받아 보고(`ASSET_MISSING`), `Last-Modified` 로 마지막 배포 시각을, https 인증서 남은 날(21일 아래 주의 · 7일 아래 위험)을 알립니다.
  - **`HttpClient` 를 HTTP/1.1 로 고정합니다.** 기본값(HTTP/2)은 `http://` 주소에 `Upgrade: h2c` 를 붙이는데 Node 개발 서버가 그것을 웹소켓 업그레이드로 받아 연결을 붙잡아, 로컬에서 10초 시간 초과가 났습니다(고친 뒤 0.22초).
  - 주소는 `admin.site-check.*-url` 이고 기본값은 운영 주소, `local` 프로파일은 개발 서버(3000 · 4000 · 4100 · 4200 · 4300)입니다. 60초 담아 두고 `AdminWarmup` 이 5분마다(`admin.keep-warm.sites-ms`) 다시 점검합니다. 공개 주소만 다루므로 둘러보기도 같은 값을 받습니다(`markOnly`).
- **DB 접속 정보가 없어도 서비스는 떠야 합니다.** `DataSourceAutoConfiguration` 을 제외해 `ADMIN_DB_URL` 이 비어 있어도 기동되고 `/admin/status` 와 `/admin/services` 가 동작한다.
- **표가 없거나 권한이 없어도 502 로 무너지지 않습니다.** `to_regclass` 로 표 존재 여부를 먼저 본 뒤 `has_table_privilege(current_user, ..., 'SELECT')` 를 확인한다(없는 표에 바로 `has_table_privilege` 를 부르면 오류).
- **민감 컬럼은 SQL 에서 아예 조회하지 않습니다.**
  - `member.estate_kakao`: `refresh_token`, `access_token`, `kakao_user_id` 제외
  - `api.openapi_api_key`: `key_hash` 제외
- **대용량 실거래 표(`estate.apt_trade`, `estate.apt_rent`)에서 `count(*)` 나 전체 `max(created_at)` 을 실행하지 말 것.** 건수는 `pg_class.reltuples` 추정치, 최신 적재 시각은 최신 `(deal_year, deal_month)` 파티션 범위에서만 조회한다.
- **빠르게 답하는 장치(2026-12-22 사용자 지적: "관리자 페이지에서 데이터들이 너무 늦게떠")**. 지울 경우 대시보드 · 배치가 다시 1~2초로 돌아간다.
  - `AdminTaskConfig` 에 일꾼 묶음이 둘 있다. `adminQueryExecutor`(4개)는 서로 기다리지 않는 짧은 조회만, `adminRefreshExecutor`(1개)는 만료된 값을 뒤에서 다시 읽는 일만 돌린다. **다시 읽는 일은 조회 일꾼을 기다리므로 같은 묶음에 넣지 말 것**(서로 기다리다 멈춘다). 조회 일꾼 수는 DB 풀(6)보다 작게 둔다.
  - 대시보드는 네 묶음을 조회 일꾼에 맡기고 배치는 요청 스레드에서 센다(배치 안의 표별 조회가 조회 일꾼을 쓰기 때문).
  - `StaleCache` 는 기한 안이면 담아 둔 값을, 기한을 넘었어도 `maxStaleMs` 안이면 담아 둔 값을 바로 주고 뒤에서 한 번만 다시 읽는다. 그보다 오래됐거나 새로 고침이면 그 자리에서 읽는다. **서비스 상태를 몇 시간 묵은 값으로 보여 주지 않으려고 `maxStaleMs` 를 둔다.**
  - `AdminWarmup` 이 기동 뒤 배치 현황 · 대시보드의 회원 · OpenAPI · 접속 숫자 · 표 목록을 미리 채우고, **그 뒤에도 대시보드 값은 2분마다, 표 목록은 10분마다 뒤에서 다시 채운다**(같은 날 사용자 지적: "캐시 생성전에 처음에 너무 느려"). 관리자 페이지는 가끔 여는 화면이라 한동안 아무도 안 보면 값이 묵어 다음 사람이 다시 세는 동안 기다렸고, 대시보드의 회원 · OpenAPI · 접속은 아예 담아 두지 않아 열 때마다 읽었다. 주기는 `admin.keep-warm.overview-ms` · `admin.keep-warm.tables-ms` 로 바꾼다. 묵은 값을 먼저 주는 상한은 30분(표 목록 1시간)이다. 서비스 상태는 넣지 말 것 — 기동 직후에는 자기 자신이 Eureka 목록에 아직 없어 "꺼짐" 으로 담길 수 있다.
  - 대시보드의 회원 · OpenAPI · 접속 저장 칸은 **대시보드만** 쓴다. 탭 화면(`/members` · `/openapi` · `/visits`)은 바로 읽는다(최근 활동 · 최근 접속이 묵으면 안 된다).
  - 채우는 데 0.5초 넘게 걸리면 `StaleCache` 가 `○○ 채움 n ms` 를 INFO 로 남긴다. 기동 직후 배치 현황은 0.5~0.8초다. 그 사이에 들어온 첫 대시보드만 그만큼 기다린다(운영은 Eureka 가 새 서버를 알리는 데 수십 초가 걸려 그 틈에 사람이 오지 않는다).
- **데이터 관리 줄 수 세기는 상한까지만 한다**(`select count(*) from (select 1 ... limit 10001)`). 끝까지 세면 큰 표에서 그것만으로 느리다. 실거래는 늘 한 달로 묶어 기간 인덱스(`deal_year, deal_month`)를 탄다 — 전국 한 달(전월세 6만 줄)도 0.1초 안팎이다. **기간 조건까지 풀지 말 것**(990만 줄 정렬). 단지 이름 검색은 지금 쪽에서 4쪽 앞까지만 찾아 두고 더 있으면 `total_more` 로 알린다.
- **응답 계약**: 오류는 `{"detail": {"code", "message"}}`, JSON 키는 DB 컬럼명·snake_case (`sj-lab-estate` 와 동일).

## 엔드포인트

| 경로 | 인증 | 설명 |
|---|---|---|
| `GET /admin/status` | 없음 | 서비스 가동·DB 준비·관리자 판정 기준(`admin_source`) (Verify 용) |
| `GET /admin/me` | 로그인 | 로그인 계정명 및 관리자 여부 (`is_admin`, `view_mode`, `admin_source`) |
| `GET /admin/overview?refresh=` | 로그인 | 서비스 · 회원 · OpenAPI · 배치 핵심 요약 |
| `GET /admin/services?refresh=` | 로그인 | Eureka 등록 서비스 및 HTTP 응답 점검 (15초 캐시, 만료 뒤 5분까지는 담아 둔 값을 먼저 주고 뒤에서 다시 점검). 둘러보기는 내부 주소 가림 |
| `GET /admin/members` | 로그인 | 회원 활동 요약 · 회원별 집계(관심 · 임장 기록 · 계획 · 사진 · 영상 · 본 매물 · 메모 · 최근 본) · 최근 활동 20건. 둘러보기는 아이디 · 단지 가림 |
| `GET /admin/openapi?days=14` | 로그인 | OpenAPI 키 요약 · 일별 호출량 · API별 순위 · 키 목록. 둘러보기는 키 주인 · 앞자리 · 이름 가림 |
| `GET /admin/batches?refresh=` | 로그인 | 수집 표별 건수 · 최신 적재 시각 · 상태 (60초 캐시, 2분마다 뒤에서 다시 셈, 만료 뒤 30분까지는 담아 둔 값을 먼저 줌. 표 25개를 일꾼 넷이 나눠 세고 비슷한 단지 AI 색인 3줄 · 비교 요약 1줄을 더함) |
| `GET /admin/db?refresh=` | 로그인 | DB 상태판 — 크기 어림 · 스키마별 · 큰 표 15개 · 연결(계정 · 프로그램별) · 지금 도는 쿼리 · 잠금 대기 · 캐시 적중률 · 경고. 30초 캐시, 2분마다 뒤에서 다시 읽음. 둘러보기는 DB 계정 · 프로그램 이름 · 쿼리 글 가림 |
| `GET /admin/estate-calendar?refresh=` | 로그인 | 실거래 수집 달력 — 실거래 표 여덟 개의 거래 연월별 건수 · 빠진 달 · 적게 들어온 달 · 수집 멈춤 · 경고. 마지막으로 센 값을 바로 줌(전 기간 일주일에 한 번 · 최근 두 해 3시간마다, 세는 중이면 `counting:true`). 새로 고침은 관리자만, 최근 두 해를 뒤에서 다시 셈 |
| `GET /admin/facility-repairs?refresh=` | 로그인 | 시설물 보수 처리 현황 — 보수 필요 시설물 수 · 상태별(미완료 · 접수 · 처리중 · 보류 · 완료) · 완료율 · 평균 처리 기간 · 현장 상태별 · 시군구별 · 최근 12개월 · 목록 · 경고(계획일 넘김 · 14일 넘은 미완료 · 보류). 5분 캐시, 10분마다 뒤에서 다시 읽음. 권한 없으면 `NO_PRIVILEGE` |
| `GET /admin/deploys?refresh=` | 로그인 | 배포 · 가동 현황 — 서비스마다 지금 떠 있는 판(이미지 태그) · 바꾸는 중인 판 · 가동 시간 · 재시작 · 마지막 종료 이유와 시각 · 메모리 사용량과 한도 · 경고. 쿠버네티스 API(읽기 전용 Role), 클러스터 밖이면 Eureka 등록 시각만(`source=eureka`). 20초 캐시. 둘러보기는 노드 · 인스턴스 이름 가림 |
| `GET /admin/sites?refresh=` | 로그인 | 운영 사이트 점검 — 다섯 정적 사이트의 상태(`OK` · `HUB_FALLBACK` · `MARKER_MISSING` · `ASSET_MISSING` · `NOT_FOUND` · `HTTP_ERROR` · `UNREACHABLE`) · 응답 시간 · 스크립트 파일 · 마지막 배포 시각 · 인증서 남은 날 · 경고. 60초 캐시, 5분마다 뒤에서 다시 점검. DB 를 쓰지 않음 |
| `GET /admin/data/tables` | 로그인 | 데이터 관리 표 목록(60초 캐시). 회원 표 · API 키 표는 없음 |
| `GET /admin/data/rows?table=&page=&q=&year=&month=&sgg_cd=&missing_coord=` | 로그인 | 고른 표의 줄. 한 쪽 50줄. 쪽 번호용 `total_count` · `total_more` · `last_page` 를 함께 준다(1만 줄 = 200쪽까지만 센다). 실거래는 연도 · 월을 비우면 가장 최근 거래월, 시군구를 비우면 전국이고 최근 거래부터(`deal_day desc, id desc`) 준다. 단지 표는 이름 · 키를 인덱스로 찾고, 주소 검색은 `estate_complex_search_trgm.sql` 인덱스가 있을 때만 한다. 좌표 없는 단지는 `geocode_status` 인덱스로 읽음. 둘러보기는 이름 · 주소 · 좌표 · 전화 가림 |
| `GET /admin/visits?days=14` | 로그인 | 사이트 접속 현황 — 오늘 · 기간 열람과 방문자, 일별 추세, 사이트별, 폰 비율, 로그인 화면 본 수 |
| `POST /admin/visits` | 선택 | 접속 기록 한 건(`{site, path, mobile}`). login 만 출입증 없이, 늘 204 |
| `PUT /admin/openapi/policy` | 관리자 | 계정 하루 한도 · 정지(`{owner_username, daily_quota, suspended, reason}`). 정지 아님 + 한도 비움이면 줄을 지워 기본값으로. `/admin/openapi` 응답의 키 줄에 `effective_quota` · `policy_quota` · `suspended` · `suspend_reason` 과 `policy_ready` 가 붙는다 |
| `GET /admin/notices` | 로그인 | 공지 목록 최근 100개(`status` = `LIVE`/`SCHEDULED`/`ENDED`/`OFF`). 둘러보기는 작성자 가림 |
| `POST /admin/notices` | 관리자 | 공지 올리기(`{message, level, sites, link_url, starts_at, ends_at}`), 201 |
| `PUT /admin/notices/{noticeId}` | 관리자 | 공지 고치기(내린 공지는 다시 올라간다) |
| `DELETE /admin/notices/{noticeId}` | 관리자 | 공지 내리기(`use_yn='n'`, 지우지 않음), 204 |
| `GET /admin/notices/active?site=` | 없음 | 지금 게시 중인 공지(사이트별, 최대 3개). 30초 캐시, 오류 때도 빈 목록 |

데이터 API 는 관리자에게는 전부, 그 밖의 로그인 계정에게는 가린 응답(`masked: true`)을 준다. `refresh=true` 는 관리자만 먹는다.

## README 유지 규칙

기능·API·환경변수·배포 방식이 바뀌면 같은 작업에서 `README.md` 도 함께 갱신한다.

## 외부 연동 상태(`IntegrationStatusService`, `GET /admin/integrations`, 2026-12-23)

- Eureka 로 `SJ-LAB-ESTATE` · `SJ-LAB-AUTHSERVER` · `MAPSERVICE-REST` 서버를 **하나하나** 찾아 `directRestTemplate` 으로 `<context>/internal/integrations` 를 받는다(게이트웨이는 그 주소를 404 로 막으므로 거치지 않는다). 서버가 더 생기면 `SOURCES` 에 한 줄 더한다.
- 같은 서비스의 서버가 여럿이면 숫자는 더하고 시각은 가장 늦은 것을 쓴다. 우리 쪽 하루 한도는 서버마다 따로 세므로 **가장 많이 쓴 서버의 수(`cap_peak`)** 로 견준다.
- 상태는 위에서부터 먼저 맞는 것: 꺼짐(`OFF`) → 잠시 멈춤(`BLOCKED`, 키면 위험 · 한도면 주의) → 마지막이 키 · 설정 오류(`KEY_ERROR`, 위험) → 상대 한도 초과(`QUOTA`) → 일부 서버만 키(`PARTIAL`) → 우리 한도 다 씀(`CAP_REACHED`) → 마지막 호출 실패 · 오늘 3번 이상이고 20% 넘게 실패(`DEGRADED`) → 한도 80%(`CAP_NEAR`) → 정상(`OK`) → 아직 안 부름(`IDLE`). 기록이 서버 메모리라 **`IDLE` 은 문제로 보지 않는다.**
- 404 는 "기능이 없는 판"(배포 전)으로 따로 적는다. 판(`format`)이 다르면 그 서버를 건너뛴다.
- 30초 캐시(`StaleCache`). 키 · 주소가 없어 둘러보기도 같은 값(`markOnly`). 수집 배치(scheduler)의 공공데이터 키는 기록기를 달지 않아 여기 없다 — 응답의 `not_covered` 로 알린다.
- 서비스 쪽 기록기 규칙은 sj-lab-estate `CLAUDE.md` 의 "외부 연동 호출 기록" 절.
