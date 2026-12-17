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
