package local.tradition.tool;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明一个方法可被模型调用。方法所在 bean 必须是 Spring 组件。
 * 参数名取编译期 -parameters 的真实名，参数说明取 {@link ToolParam}。
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface AgentTool {

    /** 工具名，模型看到的就是这个，用 snake_case。 */
    String name();

    /** 给模型看的能力说明，写清楚"做什么 + 什么时候用"。 */
    String description();

    ToolSideEffect sideEffect() default ToolSideEffect.NONE;
}
