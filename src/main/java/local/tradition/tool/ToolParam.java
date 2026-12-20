package local.tradition.tool;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** 工具方法参数说明，用于生成 JSON Schema。 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.PARAMETER)
public @interface ToolParam {

    /** 参数说明，写给模型看。 */
    String value();

    /** 是否必填，默认必填。 */
    boolean required() default true;
}
