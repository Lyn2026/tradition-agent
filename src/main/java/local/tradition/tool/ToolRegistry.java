package local.tradition.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import local.tradition.llm.ToolSpec;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Component;

import java.lang.annotation.Annotation;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.*;

/**
 * 工具注册表：启动时扫描所有 Spring bean 上的 @AgentTool 方法，
 * 生成 JSON Schema 交给模型；运行时按名字反射调用。
 *
 * 工具执行异常不向上抛，而是包装成 "ERROR: ..." 文本回填给模型，
 * 让它自己看错误信息纠正参数重试——这是 function-calling 循环的标配做法。
 */
@Component
public class ToolRegistry {

    private static final Logger log = LoggerFactory.getLogger(ToolRegistry.class);

    private record Binding(Object bean, Method method, ToolSpec spec, List<Parameter> params) {}

    /**
     * 外部工具（MCP server 等）：不来自 Spring bean，由 provider 在运行期注册进来。
     * source 是该工具的来源标记，写进 trace 用，例如 "mcp:demo"。
     */
    public record ExternalTool(ToolSpec spec, String source, java.util.function.Function<String, String> invoker) {}

    private final Map<String, Binding> bindings = new LinkedHashMap<>();
    /**
     * volatile + 写时整体替换：specs()/invoke() 在请求线程里无锁读，
     * 直接 put 一个 LinkedHashMap 会让读方看到半张表（和 SkillRegistry 同一个坑）。
     */
    private volatile Map<String, ExternalTool> externals = Map.of();
    private final ObjectMapper mapper = new ObjectMapper();

    public ToolRegistry(ApplicationContext ctx, local.tradition.config.AgentProperties props) {
        for (String beanName : ctx.getBeanDefinitionNames()) {
            Object bean;
            try {
                bean = ctx.getBean(beanName);
            } catch (Exception ignored) {
                continue;   // 懒加载或条件不满足的 bean 直接跳过
            }
            if (bean == null || bean.getClass().getName().startsWith("org.springframework")) continue;
            register(bean);
        }
        applyPptMode(props.pptMode());
        warnUnlabeledSideEffects();
        log.info("已注册工具 {} 个：{}", bindings.size(), bindings.keySet());
    }

    /**
     * ppt-mode=model 时摘掉 generate_pptx。
     *
     * <p>为什么在注册表这一层摘、而不是在 PptTools 里判断开关再拒绝：
     * 只有工具从 specs() 消失，模型才是"根本没有这个选项"，
     * 而不是先选了它、再被拒绝一次——后者会浪费一轮，还会诱导它反复重试。
     * 保留 @AgentTool 注解不动，所以改回来只要动一行配置。
     */
    private void applyPptMode(String pptMode) {
        if (!"model".equals(pptMode)) return;
        Binding removed = bindings.remove("generate_pptx");
        log.info("ppt-mode=model：{} 已从工具表摘除，PPT 改由模型自己写脚本生成",
                removed == null ? "（generate_pptx 本就不存在）" : "generate_pptx");
        warnUnlabeledSideEffects();
    }

    private void register(Object bean) {
        for (Method m : bean.getClass().getMethods()) {
            AgentTool anno = m.getAnnotation(AgentTool.class);
            if (anno == null || m.isBridge() || m.isSynthetic()) continue;

            List<Parameter> params = new ArrayList<>();
            Map<String, Object> properties = new LinkedHashMap<>();
            List<String> required = new ArrayList<>();

            for (Parameter p : m.getParameters()) {
                ToolParam tp = p.getAnnotation(ToolParam.class);
                params.add(p);
                if (tp == null) continue;

                Map<String, Object> prop = new LinkedHashMap<>();
                prop.put("type", jsonType(p.getType()));
                prop.put("description", tp.value());
                if (p.getType().isEnum()) {
                    List<String> values = new ArrayList<>();
                    for (Object c : p.getType().getEnumConstants()) values.add(c.toString());
                    prop.put("enum", values);
                }
                properties.put(p.getName(), prop);
                if (tp.required()) required.add(p.getName());
            }

            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("type", "object");
            schema.put("properties", properties);
            schema.put("required", required);

            ToolSpec spec = new ToolSpec(anno.name(), anno.description(), schema);
            Binding previous = bindings.put(anno.name(), new Binding(bean, m, spec, params));
            if (previous != null) {
                log.warn("工具名重复被覆盖：{}（{} -> {}）",
                        anno.name(), previous.bean().getClass().getSimpleName(), bean.getClass().getSimpleName());
            }
        }
    }

    /**
     * 注册一个外部工具（MCP server 的工具走这里）。
     * invoker 收 JSON 参数串、回字符串结果，约定与本类的 invoke 一致：不抛异常，错误包成 "ERROR: ..."。
     *
     * @param source 来源标记，进 trace，建议写成 "mcp:<serverName>"
     */
    public synchronized void registerExternal(ToolSpec spec, String source,
                                             java.util.function.Function<String, String> invoker) {
        Map<String, ExternalTool> next = new LinkedHashMap<>(externals);
        ExternalTool previous = next.put(spec.name(), new ExternalTool(spec, source, invoker));
        externals = Collections.unmodifiableMap(next);
        if (previous != null) log.warn("外部工具名重复被覆盖：{}", spec.name());
        log.info("外部工具已挂载：{} [{}]（本地 {} + 外部 {}）",
                spec.name(), source, bindings.size(), externals.size());
    }

    /** 来源不明确的调用方用这个，标记成 "mcp"。 */
    public void registerExternal(ToolSpec spec, java.util.function.Function<String, String> invoker) {
        registerExternal(spec, "mcp", invoker);
    }

    /**
     * 这个工具从哪来：本地 "local"，外部返回注册时的 source（如 "mcp:demo"），不存在返回 null。
     * 只做查找，不加锁：externals 是 volatile 写时替换的不可变表，读到的永远是完整快照。
     */
    public String sourceOf(String name) {
        ExternalTool ext = externals.get(name);
        if (ext != null) return ext.source();
        return bindings.containsKey(name) ? "local" : null;
    }

    public synchronized void unregisterExternal(String name) {
        Map<String, ExternalTool> next = new LinkedHashMap<>(externals);
        next.remove(name);
        externals = Collections.unmodifiableMap(next);
    }

    private List<String> allNames() {
        List<String> names = new ArrayList<>(bindings.keySet());
        names.addAll(externals.keySet());
        return names;
    }

    /** 本地工具在前、外部工具在后，顺序稳定，便于比对模型的实际选择。 */
    public List<ToolSpec> specs() {
        List<ToolSpec> all = new ArrayList<>();
        for (Binding b : bindings.values()) all.add(b.spec());
        for (ExternalTool e : externals.values()) all.add(e.spec());
        return all;
    }

    public boolean contains(String name) {
        return bindings.containsKey(name) || externals.containsKey(name);
    }

    /** 执行工具，永不抛异常：失败信息作为工具结果返回给模型。 */
    public String invoke(String name, String argumentsJson) {
        Binding b = bindings.get(name);
        if (b == null) {
            ExternalTool ext = externals.get(name);
            if (ext != null) {
                try {
                    return ext.invoker().apply(argumentsJson);
                } catch (Exception e) {
                    return "ERROR: 外部工具 " + name + " 调用失败：" + e.getClass().getSimpleName() + ": " + e.getMessage();
                }
            }
            return "ERROR: 未知工具 " + name + "。可用工具：" + String.join(", ", allNames());
        }
        JsonNode args;
        try {
            args = (argumentsJson == null || argumentsJson.isBlank())
                    ? mapper.createObjectNode() : mapper.readTree(argumentsJson);
        } catch (Exception e) {
            return "ERROR: 参数不是合法 JSON：" + argumentsJson;
        }

        Object[] values = new Object[b.params().size()];
        for (int i = 0; i < b.params().size(); i++) {
            Parameter p = b.params().get(i);
            JsonNode node = args.path(p.getName());
            try {
                values[i] = coerce(p.getType(), node, p);
            } catch (Exception e) {
                return "ERROR: 参数 " + p.getName() + " 转换失败：" + e.getMessage();
            }
        }

        try {
            Object result = b.method().invoke(b.bean(), values);
            return stringify(result);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            // 必须带上工具名和"模型实际传进来的参数"：只给异常类名和 message 时，
            // 模型知道"错了"，但不知道"是哪次调用、传了什么错的"。
            // 实测一次 read_file 报"文件不存在"后，模型下一轮才靠猜换成 list_dir。
            return "ERROR: " + name + "(" + argsPreview(argumentsJson) + ") "
                    + cause.getClass().getSimpleName() + ": " + cause.getMessage();
        } catch (Exception e) {
            return "ERROR: 工具调用失败 " + name + ": " + e.getMessage();
        }
    }
    public ToolSideEffect sideEffect(String name) {
        // TODO(你)：
        Binding binding = bindings.get(name);
        ToolSideEffect toolSideEffect = null;
        if(binding != null) {
            AgentTool annotation = (AgentTool) binding.method.getAnnotation(AgentTool.class);
            toolSideEffect = annotation.sideEffect();
        }
        return externals.containsKey(name) ? ToolSideEffect.EXEC : toolSideEffect;
    }

    /** 名字一看就会改磁盘/执行命令的工具。漏标时至少要能被告警捞出来。 */
    private static final Set<String> SUSPECT_SIDE_EFFECTS =
            Set.of("run_shell", "run_cmd", "write_file", "delete_file", "generate_pptx");

    /**
     * 启动期体检：名字看起来有副作用、却没显式声明 sideEffect 的工具。
     *
     * <p>判据是 sideEffect() == NONE，不是 == null：注解属性有默认值，永远不为 null，
     * 用 null 判断等于永不告警（这是个很安静的坑）。
     *
     * <p>只 WARN 不 fail-fast：一个注解不该拦住"先把服务起来"。但必须 WARN 到显眼——
     * 忘标的工具在 ask 模式下等于自动获得写权限，审批会从它身上漏过去。
     */
    private void warnUnlabeledSideEffects() {
        List<String> unlabeled = new ArrayList<>();
        for (Map.Entry<String, Binding> e : bindings.entrySet()) {
            String name = e.getKey();
            if (!name.startsWith("run_") && !SUSPECT_SIDE_EFFECTS.contains(name)) continue;
            if (e.getValue().method.getAnnotation(AgentTool.class).sideEffect() == ToolSideEffect.NONE) {
                unlabeled.add(name);
            }
        }
        if (!unlabeled.isEmpty()) {
            log.warn("这些工具有副作用但没标 @AgentTool(sideEffect=...)，ask 模式下会被当零风险放行：{}", unlabeled);
        }
    }
    /** 参数预览：进 ERROR 文案前折叠空白并截断，避免一条巨长参数把上下文吃掉。 */
    private static String argsPreview(String argumentsJson) {
        if (argumentsJson == null || argumentsJson.isBlank()) return "";
        String flat = argumentsJson.replaceAll("\\s+", " ").strip();
        return flat.length() > 120 ? flat.substring(0, 120) + "…" : flat;
    }

    // ---------------- 类型映射与转换 ----------------

    private static String jsonType(Class<?> type) {
        if (type == String.class || type == CharSequence.class) return "string";
        if (type == int.class || type == Integer.class || type == long.class || type == Long.class) return "integer";
        if (type == double.class || type == Double.class || type == float.class || type == Float.class) return "number";
        if (type == boolean.class || type == Boolean.class) return "boolean";
        if (List.class.isAssignableFrom(type)) return "array";
        return "string";
    }

    private static Object coerce(Class<?> type, JsonNode node, Parameter p) {
        boolean missing = node == null || node.isMissingNode() || node.isNull();
        if (missing) {
            ToolParam tp = p.getAnnotation(ToolParam.class);
            if (tp != null && tp.required()) {
                throw new IllegalArgumentException("必填参数缺失");
            }
            if (type == int.class) return 0;
            if (type == long.class) return 0L;
            if (type == double.class) return 0d;
            if (type == boolean.class) return false;
            return null;
        }
        if (type == String.class) return node.asText();
        if (type == int.class || type == Integer.class) return node.asInt();
        if (type == long.class || type == Long.class) return node.asLong();
        if (type == double.class || type == Double.class) return node.asDouble();
        if (type == boolean.class || type == Boolean.class) return node.asBoolean();
        if (List.class.isAssignableFrom(type)) {
            List<String> out = new ArrayList<>();
            if (node.isArray()) node.forEach(n -> out.add(n.asText()));
            else out.add(node.asText());
            return out;
        }
        return node.asText();
    }

    private String stringify(Object result) {
        if (result == null) return "OK";
        if (result instanceof String s) return s;
        try {
            return mapper.writeValueAsString(result);
        } catch (Exception e) {
            return String.valueOf(result);
        }
    }
}
