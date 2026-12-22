package com.sjlab.admin.controller;

import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.sjlab.admin.service.NoticeService;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * 오류 응답 형식을 한 곳에서 맞춘다.
 *
 * <pre>{"detail": {"code": "...", "message": "..."}}</pre>
 *
 * <p>sj-lab-estate 와 같은 오류 계약이다.
 */
@RestControllerAdvice
public class AdminExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(AdminExceptionHandler.class);

    @ExceptionHandler(AdminController.UnauthorizedException.class)
    public ResponseEntity<Map<String, Object>> handleUnauthorized(
            AdminController.UnauthorizedException e) {
        return body(HttpStatus.UNAUTHORIZED, e.code, e.getMessage());
    }

    @ExceptionHandler(AdminController.ForbiddenException.class)
    public ResponseEntity<Map<String, Object>> handleForbidden(AdminController.ForbiddenException e) {
        return body(HttpStatus.FORBIDDEN, e.code, e.getMessage());
    }

    @ExceptionHandler(AdminController.BadRequestException.class)
    public ResponseEntity<Map<String, Object>> handleBadRequest(AdminController.BadRequestException e) {
        return body(HttpStatus.BAD_REQUEST, e.code, e.getMessage());
    }

    @ExceptionHandler(AdminController.NotReadyException.class)
    public ResponseEntity<Map<String, Object>> handleNotReady(AdminController.NotReadyException e) {
        return body(HttpStatus.SERVICE_UNAVAILABLE, e.code, e.getMessage());
    }

    @ExceptionHandler(NoticeService.NotFoundException.class)
    public ResponseEntity<Map<String, Object>> handleNotFound(NoticeService.NotFoundException e) {
        return body(HttpStatus.NOT_FOUND, e.code, e.getMessage());
    }

    /** 공지 · 키 정책 저장이 DB 에서 막힌 경우(권한 · 제약). 아래 Exception 처리의 "조회 실패" 로 보이지 않게 따로 둔다. */
    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<Map<String, Object>> handleDataAccess(DataAccessException e) {
        log.error("관리자 DB 작업 실패", e);
        return body(HttpStatus.BAD_GATEWAY, "DB_FAILED", "DB 작업에 실패했습니다: " + e.getClass().getSimpleName());
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, Object>> handleTypeMismatch(
            MethodArgumentTypeMismatchException e) {
        return body(HttpStatus.BAD_REQUEST, "INVALID_PARAMETER", "파라미터 형식이 올바르지 않습니다.");
    }

    /** 없는 방법(예: 없앤 DELETE /visits)은 405 로 답한다 — 아래 Exception 처리로 빠지면 502 "조회 실패" 로 보인다. */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMethodNotSupported(HttpRequestMethodNotSupportedException e) {
        return body(HttpStatus.METHOD_NOT_ALLOWED, "METHOD_NOT_ALLOWED", "지원하지 않는 요청 방법입니다.");
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<Map<String, Object>> handleMissingParam(
            MissingServletRequestParameterException e) {
        return body(
                HttpStatus.BAD_REQUEST, "MISSING_PARAMETER", e.getParameterName() + " 는 필수입니다.");
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleOther(Exception e) {
        log.error("관리자 조회 실패", e);
        return body(
                HttpStatus.BAD_GATEWAY,
                "QUERY_FAILED",
                "관리자 데이터를 조회하지 못했습니다: " + e.getClass().getSimpleName());
    }

    private ResponseEntity<Map<String, Object>> body(
            HttpStatus status, String code, String message) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("code", code);
        detail.put("message", message);
        Map<String, Object> wrapper = new LinkedHashMap<>();
        wrapper.put("detail", detail);
        return ResponseEntity.status(status).body(wrapper);
    }
}
