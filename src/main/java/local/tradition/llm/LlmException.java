package local.tradition.llm;

/** 模型接入层异常，统一由 web 层转成 502 返回。 */
public class LlmException extends RuntimeException {
    public LlmException(String message) {
        super(message);
    }

    public LlmException(String message, Throwable cause) {
        super(message, cause);
    }
}
