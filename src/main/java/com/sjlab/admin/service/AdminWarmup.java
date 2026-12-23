package com.sjlab.admin.service;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 대시보드와 데이터 관리가 쓰는 값을 뒤에서 미리 채워 둔다(2026-12-22).
 *
 * <ul>
 *   <li>기동이 끝나면 한 번 채운다. 배포 직후 처음 들어온 관리자가 몇 초씩 기다리던 것을 없앤다.</li>
 *   <li>그 뒤에도 대시보드 값은 2분마다, 데이터 관리 표 목록은 10분마다 다시 채운다. 관리자 페이지는 가끔 열어
 *       보는 화면이라, 한동안 아무도 안 보면 담아 둔 값이 너무 묵어 다음 사람이 다시 세는 동안 기다렸다.</li>
 * </ul>
 * 일정은 일을 맡기기만 하고 기다리지 않는다. 같은 값을 이미 채우고 있으면 겹쳐 돌리지 않는다({@link StaleCache}).
 * 2분마다 드는 DB 일은 배치 표 17개의 추정 건수 · 최근 적재 시각과 회원 · OpenAPI · 접속 요약 조회다.
 * 운영 사이트 점검(2026-12-23)은 DB 를 쓰지 않고 5분마다 다섯 사이트를 받아 본다.
 * DB 상태판(2026-12-23)도 같은 2분 주기에 다시 읽는다. 카탈로그 · 통계 뷰만 읽지만 DB 가 바쁠 때 몇 초가 걸려서다.
 *
 * <p>서비스 상태는 미리 채우지 않는다. 기동 직후에는 자기 자신이 Eureka 목록에 아직 없어
 * 멀쩡한 서비스를 "꺼짐" 으로 담아 둘 수 있다. 그 점검은 0.1초 안팎이라 미리 할 까닭도 없다.
 */
@Component
public class AdminWarmup {

    private final AdminService adminService;
    private final DataBrowseService dataBrowseService;
    private final DbHealthService dbHealthService;
    private final SiteCheckService siteCheckService;
    private final FacilityRepairService facilityRepairService;
    private final EstateCalendarService estateCalendarService;

    public AdminWarmup(
            AdminService adminService,
            DataBrowseService dataBrowseService,
            DbHealthService dbHealthService,
            SiteCheckService siteCheckService,
            FacilityRepairService facilityRepairService,
            EstateCalendarService estateCalendarService) {
        this.adminService = adminService;
        this.dataBrowseService = dataBrowseService;
        this.dbHealthService = dbHealthService;
        this.siteCheckService = siteCheckService;
        this.facilityRepairService = facilityRepairService;
        this.estateCalendarService = estateCalendarService;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warm() {
        adminService.warm();
        dataBrowseService.warm();
        dbHealthService.warm();
        siteCheckService.warm();
        facilityRepairService.warm();
    }

    /**
     * 실거래 수집 달력(2026-12-23)은 기동 1분 뒤 처음, 그 뒤 3시간마다 센다. 전 기간은 일주일에 한 번이고 나머지는 최근 두 해만이다.
     * 기동 직후 다른 값을 채우는 동안 4천만 건 인덱스를 함께 읽지 않게 1분 늦춘다. 이 서비스만의 일꾼에서 돌아 다른 탭을 막지 않는다.
     */
    @Scheduled(
            initialDelayString = "${admin.keep-warm.calendar-start-ms:60000}",
            fixedDelayString = "${admin.keep-warm.calendar-ms:10800000}")
    public void keepCalendarWarm() {
        estateCalendarService.scheduledRefresh();
    }

    /** 운영 사이트 점검(2026-12-23)은 5분마다 한다. 다섯 사이트 첫 화면 + 스크립트 하나씩이라 가볍다. */
    @Scheduled(
            initialDelayString = "${admin.keep-warm.sites-ms:300000}",
            fixedDelayString = "${admin.keep-warm.sites-ms:300000}")
    public void keepSitesWarm() {
        siteCheckService.warm();
    }

    @Scheduled(
            initialDelayString = "${admin.keep-warm.overview-ms:120000}",
            fixedDelayString = "${admin.keep-warm.overview-ms:120000}")
    public void keepOverviewWarm() {
        adminService.warm();
        dbHealthService.warm();
    }

    @Scheduled(
            initialDelayString = "${admin.keep-warm.tables-ms:600000}",
            fixedDelayString = "${admin.keep-warm.tables-ms:600000}")
    public void keepTablesWarm() {
        dataBrowseService.warm();
        // 시설물 보수 현황(2026-12-23)도 10분마다. 현장조사는 하루 몇 건이고 읍면동 경계 맞추기가 몇 초 든다.
        facilityRepairService.warm();
    }
}
