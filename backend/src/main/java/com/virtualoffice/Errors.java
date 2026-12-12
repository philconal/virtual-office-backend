package com.virtualoffice;

import com.virtualoffice.workflow.WorkflowSteps;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice
class Errors {
    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> status(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).body(Map.of("error", e.getReason() == null ? reason(e) : e.getReason()));
    }

    // Web cần biết bước nào sai để tô đúng bước trong trình sửa, không chỉ câu báo lỗi.
    @ExceptionHandler(WorkflowSteps.InvalidStep.class)
    ResponseEntity<Map<String, Object>> invalidStep(WorkflowSteps.InvalidStep e) {
        var body = new java.util.LinkedHashMap<String, Object>();
        body.put("error", e.getReason());
        body.put("stepIndex", e.stepIndex);
        body.put("stepId", e.stepId);
        return ResponseEntity.badRequest().body(body);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<Map<String, String>> invalid(MethodArgumentNotValidException e) {
        var f = e.getBindingResult().getFieldError();
        return ResponseEntity.badRequest()
                .body(Map.of("error", f == null ? "Dữ liệu không hợp lệ" : f.getField() + ": " + f.getDefaultMessage()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Map<String, String>> unreadable(HttpMessageNotReadableException e) {
        return ResponseEntity.badRequest().body(Map.of("error", "Nội dung yêu cầu không hợp lệ"));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<Map<String, String>> mismatch(MethodArgumentTypeMismatchException e) {
        return ResponseEntity.badRequest().body(Map.of("error", "Tham số không hợp lệ: " + e.getName()));
    }

    private static String reason(ResponseStatusException e) {
        var s = HttpStatus.resolve(e.getStatusCode().value());
        return s == null ? "Error" : s.getReasonPhrase();
    }
}
