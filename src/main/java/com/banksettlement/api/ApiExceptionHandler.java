package com.banksettlement.api;
import com.banksettlement.application.*;
import com.banksettlement.domain.InsufficientBalanceException;
import jakarta.validation.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
@RestControllerAdvice
public class ApiExceptionHandler {
    @ExceptionHandler(NotFoundException.class)
    ResponseEntity<Dtos.ErrorResponse> notFound(NotFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new Dtos.ErrorResponse(e.getMessage()));
    }
    @ExceptionHandler(SettlementAlreadyRunningException.class)
    ResponseEntity<Dtos.ErrorResponse> alreadyRunning(SettlementAlreadyRunningException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(new Dtos.ErrorResponse(e.getMessage()));
    }
    @ExceptionHandler(ReversalRejectedException.class)
    ResponseEntity<Dtos.ErrorResponse> reversalRejected(ReversalRejectedException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(new Dtos.ErrorResponse(e.getMessage()));
    }
    @ExceptionHandler(IdempotencyConflictException.class)
    ResponseEntity<Dtos.ErrorResponse> idempotencyConflict(IdempotencyConflictException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(new Dtos.ErrorResponse(e.getMessage()));
    }
    /**
     * 유니크 제약 위반(동시 중복 생성/수집/개설 등)은 500이 아니라 409로 응답한다
     * (ECC 감사 중요5). 제약 이름·SQL 등 내부 정보와 기존 데이터 존재 여부를
     * 구분해 알려주지 않도록 메시지는 일반화한다.
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<Dtos.ErrorResponse> dataIntegrityViolation(DataIntegrityViolationException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new Dtos.ErrorResponse("이미 존재하는 데이터와 충돌했습니다. 중복 요청인지 확인하세요."));
    }
    /**
     * 잔액 부족/한도 초과는 요청 형식 오류가 아니라 처리 불가 상태라 422로 구분한다.
     * 예외 메시지에는 계좌번호·잔액·금액이 들어 있어 응답에는 일반화된 문구만 내보낸다
     * (상세는 내부 로그/운영 조회용으로만 남긴다).
     */
    @ExceptionHandler(InsufficientBalanceException.class)
    ResponseEntity<Dtos.ErrorResponse> insufficientBalance(InsufficientBalanceException e) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .body(new Dtos.ErrorResponse("잔액 부족으로 처리할 수 없습니다."));
    }
    @ExceptionHandler(TransferLimitExceededException.class)
    ResponseEntity<Dtos.ErrorResponse> transferLimitExceeded(TransferLimitExceededException e) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .body(new Dtos.ErrorResponse("이체 한도를 초과했습니다."));
    }
    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    ResponseEntity<Dtos.ErrorResponse> badRequest(RuntimeException e) {
        return ResponseEntity.badRequest().body(new Dtos.ErrorResponse(e.getMessage()));
    }
    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<Dtos.ErrorResponse> invalid(MethodArgumentNotValidException e) {
        String message = e.getBindingResult().getFieldErrors().stream()
                .map(f -> f.getField() + ": " + f.getDefaultMessage()).findFirst().orElse("요청 값이 올바르지 않습니다.");
        return ResponseEntity.badRequest().body(new Dtos.ErrorResponse(message));
    }
    @ExceptionHandler(ConstraintViolationException.class)
    ResponseEntity<Dtos.ErrorResponse> constraintViolation(ConstraintViolationException e) {
        String message = e.getConstraintViolations().stream()
                .map(v -> v.getPropertyPath() + ": " + v.getMessage()).findFirst()
                .orElse("요청 값이 올바르지 않습니다.");
        return ResponseEntity.badRequest().body(new Dtos.ErrorResponse(message));
    }
    /** 깨진 JSON·알 수 없는 enum 값 등 본문을 읽을 수 없는 경우도 400으로 통일한다. */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Dtos.ErrorResponse> notReadable(HttpMessageNotReadableException e) {
        return ResponseEntity.badRequest()
                .body(new Dtos.ErrorResponse("요청 본문을 읽을 수 없습니다. 형식을 확인하세요."));
    }
}
