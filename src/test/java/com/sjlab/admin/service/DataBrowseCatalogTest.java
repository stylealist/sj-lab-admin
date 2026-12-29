package com.sjlab.admin.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class DataBrowseCatalogTest {

    @Test
    void onlyListedTablesCanBeOpened() {
        assertNotNull(DataBrowseCatalog.find("estate.apt_complex"));
        assertNotNull(DataBrowseCatalog.find("estate.offi_complex"));
        assertNotNull(DataBrowseCatalog.find("estate.apt_kapt"));
        assertNotNull(DataBrowseCatalog.find("map.school"));
        assertNotNull(DataBrowseCatalog.find("map.mart"));
        // 빌라 탭 · 시설물 내업 표(2026-12-24)
        assertNotNull(DataBrowseCatalog.find("estate.rh_complex"));
        assertNotNull(DataBrowseCatalog.find("estate.rh_trade"));
        assertNotNull(DataBrowseCatalog.find("estate.sh_rent"));
        assertNotNull(DataBrowseCatalog.find("map.facility_office_work"));
        assertNull(DataBrowseCatalog.find("member.estate_favorite"));
        assertNull(DataBrowseCatalog.find("api.openapi_api_key"));
        assertNull(DataBrowseCatalog.find("estate.apt_complex;drop"));
    }

    @Test
    void tradeTablesNeedPeriodAndComplexTablesCanFilterMissingCoord() {
        DataBrowseCatalog.TableSpec trade = DataBrowseCatalog.find("estate.apt_trade");
        DataBrowseCatalog.TableSpec complex = DataBrowseCatalog.find("estate.apt_complex");
        assertEquals("trade", trade.kind);
        assertTrue(Boolean.TRUE.equals(trade.toMap().get("needs_period")));
        assertEquals("complex", complex.kind);
        assertTrue(complex.missingCoord);
        assertFalse(DataBrowseCatalog.find("map.park").missingCoord);
    }

    @Test
    void identifiersAndLikeWildcardsStayLiteral() {
        assertEquals("apt_nm", DataBrowseService.ident("apt_nm"));
        assertThrows(IllegalStateException.class, () -> DataBrowseService.ident("apt_nm;drop"));
        assertEquals("apt_seq", DataBrowseCatalog.find("estate.apt_complex").orderBy);
        assertEquals("100\\%", DataBrowseService.escapeLike("100%"));
        assertEquals(
                List.of(
                        "ix_apt_complex_jibun_trgm",
                        "ix_apt_complex_road_nm_trgm",
                        "ix_apt_complex_umd_nm_trgm"),
                DataBrowseService.addressIndexNames("estate.apt_complex"));
    }
    @Test
    void tradeTablesListNewestFirstAndOrderAcceptsOnlyDesc() {
        String order = DataBrowseCatalog.find("estate.apt_trade").orderBy;
        assertEquals("deal_day desc, id desc", DataBrowseService.orderBy(order));
        assertEquals("apt_seq", DataBrowseService.orderBy("apt_seq"));
        assertThrows(IllegalStateException.class, () -> DataBrowseService.orderBy("id; drop"));
        assertThrows(IllegalStateException.class, () -> DataBrowseService.orderBy("id asc nulls"));
        assertThrows(IllegalStateException.class, () -> DataBrowseService.orderBy("id desc2"));
    }

    @Test
    void lastPageStaysBetweenOneAndMaxPage() {
        assertEquals(1, DataBrowseService.lastPage(0));
        assertEquals(1, DataBrowseService.lastPage(50));
        assertEquals(2, DataBrowseService.lastPage(51));
        assertEquals(DataBrowseCatalog.MAX_PAGE, DataBrowseService.lastPage(DataBrowseService.COUNT_LIMIT));
        assertEquals(DataBrowseCatalog.MAX_PAGE, DataBrowseService.lastPage(1_000_000));
    }
}
