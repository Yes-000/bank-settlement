package com.banksettlement.api;
import com.banksettlement.application.*;
import org.springframework.http.*;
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
    /** 잔액 부족/한도 초과는 요청 형식 오류가 아니라 처리 불가 상태라 422로 구분한다. */
    @ExceptionHandler({com.banksettlement.domain.InsufficientBalanceException.class,
            TransferLimitExceededException.class})
    ResponseEntity<Dtos.ErrorResponse> unprocessable(RuntimeException e) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .body(new Dtos.ErrorResponse(e.getMessage()));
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
}
