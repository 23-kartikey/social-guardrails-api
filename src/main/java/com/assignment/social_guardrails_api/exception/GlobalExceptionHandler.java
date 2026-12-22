package com.assignment.social_guardrails_api.exception;

import org.springframework.http.HttpStatus;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.dao.DataIntegrityViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class GlobalExceptionHandler {
    private static final Logger log=LoggerFactory.getLogger(GlobalExceptionHandler.class);
    
    @ExceptionHandler(AuthorNotFoundException.class)
    public ResponseEntity<String> handleAuthorNotFoundException(AuthorNotFoundException ex){
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ex.getMessage());
    }

    @ExceptionHandler(PostNotFoundException.class)
    public ResponseEntity<String> handlePostNotFoundException(PostNotFoundException ex){
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ex.getMessage());
    }

    @ExceptionHandler(AlreadyLikedException.class)
    public ResponseEntity<String> handleAlreadyLikedException(AlreadyLikedException ex){
        return ResponseEntity.status(409).body(ex.getMessage());
    }

    @ExceptionHandler(BotCommentLimitException.class)
    public ResponseEntity<Void> handleBotCommentLimitException(BotCommentLimitException ex){
        var response=ResponseEntity.status(429);
        if(ex.getRetryAfterSeconds()>0) response.header(HttpHeaders.RETRY_AFTER,
            String.valueOf(ex.getRetryAfterSeconds()));
        return response.build();
    }

    @ExceptionHandler(IllegalAuthorException.class)
    public ResponseEntity<String> handleIllegalAuthorException(IllegalAuthorException ex){
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(ex.getMessage());
    }

    @ExceptionHandler(CommentDepthLimitReachedException.class)
    public ResponseEntity<?> handleCommentDepthLimitReachedException(CommentDepthLimitReachedException ex){
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body("Comment depth limit of 20 reached");
    }

    @ExceptionHandler({IllegalArgumentException.class,MethodArgumentNotValidException.class})
    public ResponseEntity<String> handleBadRequest(Exception ex) {
        if(ex instanceof MethodArgumentNotValidException invalid) {
            String message=invalid.getBindingResult().getFieldErrors().stream().findFirst()
                .map(error -> error.getField()+": "+error.getDefaultMessage()).orElse("Invalid request");
            return ResponseEntity.badRequest().body(message);
        }
        return ResponseEntity.badRequest().body(ex.getMessage());
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<String> handleConflict(DataIntegrityViolationException ex) {
        return ResponseEntity.status(409).body("Resource conflicts with existing data");
    }

    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<?> handleRuntimeException(RuntimeException ex){
        log.error("Unhandled request failure",ex);
        return ResponseEntity.status(500).body("Internal server error");
    }
}
