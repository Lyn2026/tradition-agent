package local.tradition.web;

import local.tradition.llm.LlmException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/** 统一错误出口：模型侧故障给 502，方便调用方区分"任务失败"和"服务不可用"。 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(LlmException.class)
    public ResponseEntity<Map<String, Object>> onLlm(LlmException e) {
        log.error("模型调用失败", e);
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(Map.of("error", "MODEL_UNAVAILABLE", "detail", String.valueOf(e.getMessage())));
    }

    /**
     * ResponseStatusException 必须原样保留状态码。
     * 没有这条时，它会落到下面的 Exception 兜底（500），调用方拿到的 400/404/409 全变成 500，
     * 只能去解析 body 里的文字——实测 curl 返回 dup runId POST -> 500。
     */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> onStatus(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode())
                .body(Map.of("error", "ResponseStatusException", "detail", String.valueOf(e.getMessage())));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> onOther(Exception e) {
        log.error("请求处理失败", e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Map.of("error", e.getClass().getSimpleName(), "detail", String.valueOf(e.getMessage())));
    }
}
