package local.tradition.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Agent 全局配置，对应 application.yml 的 agent.*。
 */
@ConfigurationProperties(prefix = "agent")
public record AgentProperties(
        String baseUrl,
        String model,
        double temperature,
        boolean think,
        int numCtx,
        int maxSteps,
        Duration timeBudget,
        int tokenBudget,
        Duration requestTimeout,
        int historyWindow,
        String workspaceRoot,
        String skillsRoot,
        String skillRouting,
        String systemPrompt,
        /** 工具结果指针化：超过该字符数的可重取结果，在后续轮次降级成指针 */
        int pointerMinChars,
        /** 最近 N 条工具结果保持完整，不指针化 */
        int pointerKeepRecent,
        /** 记忆里"最近原文"层的字符预算，超了就把最早一轮折进结构化摘要 */
        int memoryRecentMaxChars,
        /** 锚点（第 1 条 user，任务目标）的字符上限，超出截断但永不淘汰 */
        int memoryAnchorMaxChars,
        /** 产物输出根目录（generate_pptx 等写文件类工具的白名单），必须与技能正文里的路径约定一致 */
        String outputRoot,
        /**
         * 单个技能正文注入上限（字符）。超了截断，不是报错——但截断等于永久丢掉后半段规则，
         * 所以长技能的正确做法是主文件写短 + 细节放 references/ 让模型按需 read_file。
         */
        int skillBodyLimit,
        /** pptx 模板路径；空 = 用代码内置版式。相对路径按进程工作目录解析 */
        String pptTemplate,
        /** 模板里当封面用的页号（从 1 开始），0 = 不用 */
        Integer pptCoverPage,
        /** 模板里当目录用的页号，0 = 不用 */
        Integer pptTocPage,
        /** 模板里当内容页用的页号，逗号分隔，按顺序对应第 1..N 个内容页 */
        String pptContentPages,
        /** 模板里当结束页用的页号，0 = 不用 */
        Integer pptEndingPage,
        /**
         * PPT 生成路线开关，一个字段同时驱动工具层和技能层，避免两处配置不同步：
         * <ul>
         *   <li>{@code tool}（默认）—— 保留 generate_pptx，技能正文用 SKILL.local.md</li>
         *   <li>{@code model} —— 摘掉 generate_pptx，技能改用 SKILL.model.md，
         *       让模型自己写脚本套同一份模板，用于和 tool 路线做效果对比</li>
         * </ul>
         */
        String pptMode,
        /**
         * 模型接入协议：{@code ollama}（默认，走 /api/chat 原生协议）或 {@code openai}（走 /chat/completions）。
         * 两个实现类靠这个字段互斥装配，Agent 循环和工具层完全不用感知。
         */
        String provider,
        /** OpenAI 兼容网关的 API Key。留空时从环境变量读，仍为空则调用会直接失败（不静默降级） */
        String apiKey,
        /**
         * 强制指定技能正文档位，默认空 = 由 ppt-mode 推导（保持既有行为）。
         * <ul>
         *   <li>空 / auto —— tool 走 SKILL.local.md，model 走 SKILL.model.md</li>
         *   <li>{@code none} —— 跳过变体和本地适配版，直接用上游原生 SKILL.md。
         *       用途是做对照实验：原生正文是写给"有 generate_pptx 工具"的场景的，
         *       在 model 模式下没有该工具，正好测模型遇到"规则与工具不一致"时怎么处理</li>
         *   <li>其它值 —— 当作档位名，找 SKILL.&lt;值&gt;.md</li>
         * </ul>
         */
        String skillVariant,
        String approvalMode
) {
    public AgentProperties {
        baseUrl = (baseUrl == null || baseUrl.isBlank()) ? "http://127.0.0.1:11434" : baseUrl;
        model = (model == null || model.isBlank()) ? "nanbeige-agent" : model;
        temperature = temperature <= 0 ? 1.0 : temperature;
        numCtx = numCtx <= 0 ? 32768 : numCtx;
        maxSteps = maxSteps <= 0 ? 8 : maxSteps;
        timeBudget = (timeBudget == null || timeBudget.isZero() || timeBudget.isNegative())
                ? Duration.ofMinutes(2) : timeBudget;
        tokenBudget = tokenBudget <= 0 ? 60_000 : tokenBudget;
        requestTimeout = (requestTimeout == null) ? Duration.ofMinutes(5) : requestTimeout;
        historyWindow = historyWindow <= 0 ? 16 : historyWindow;
        workspaceRoot = (workspaceRoot == null || workspaceRoot.isBlank())
                ? System.getProperty("user.dir") + "/workspace" : workspaceRoot;
        skillsRoot = (skillsRoot == null || skillsRoot.isBlank())
                ? System.getProperty("user.dir") + "/skills" : skillsRoot;
        // model = 通用做法：模型自主选择 + 用户显式点名（默认）
        // auto  = 可选旁路：额外启用 triggers 关键词预加载，给弱模型兜底，不是通用方案
        skillRouting = (skillRouting == null || skillRouting.isBlank()) ? "model" : skillRouting.strip().toLowerCase();
        systemPrompt = (systemPrompt == null || systemPrompt.isBlank())
                ? "classpath:prompts/system.txt" : systemPrompt;
        // 实测：read_file 一条 32000 字符的结果 = 17479 tokens，占 40960 窗口的 42.7%。
        // 指针本身约 30 tokens，所以 1200 字符以下的不值得换。
        pointerMinChars = pointerMinChars <= 0 ? 1200 : pointerMinChars;
        // 最近一条必须完整：模型当轮正要拿它做决策。实测 keepRecent=1 时，
        // 第二轮起才能开始回收，单轮任务不会有收益，这是设计使然而非缺陷。
        pointerKeepRecent = pointerKeepRecent < 0 ? 1 : pointerKeepRecent;
        // 记忆不再按条数截断：16 条可以是 2400 tokens 也可以是 22000 tokens，全看用户贴多长。
        // 8000 字符 ≈ 4400 tokens，加上锚点和摘要，记忆层稳定在 6000 tokens 以内。
        memoryRecentMaxChars = memoryRecentMaxChars <= 0 ? 8000 : memoryRecentMaxChars;
        memoryAnchorMaxChars = memoryAnchorMaxChars <= 0 ? 2000 : memoryAnchorMaxChars;
        // 产物目录：单独一个根，不放在 workspace 里。
        // workspace 是"模型能随意读写的工作区"，产物目录是"要交付给人的文件"，
        // 混在一起的话，模型清理工作区时会把交付物一起删掉。
        outputRoot = (outputRoot == null || outputRoot.isBlank())
                ? "D:/nanbeige-model/output" : outputRoot.replace('\\', '/');
        // 8000 字符 ≈ 4400 tokens。40960 窗口里还要装工具 schema（1061）、记忆（~6000）、
        // 以及预留给输出的部分，一份满长技能已经占 10.7%，再大就该拆了。
        skillBodyLimit = skillBodyLimit <= 0 ? 8000 : skillBodyLimit;
        // 模板默认关闭（空字符串）：没配模板时走代码内置版式，行为与之前完全一致。
        pptTemplate = (pptTemplate == null || pptTemplate.isBlank())
                ? "" : pptTemplate.replace('\\', '/').strip();
        // 页号必须显式配，代码不猜——猜错会把目录页当内容页，整份结构就乱了
        pptCoverPage = pptCoverPage == null ? 0 : pptCoverPage;
        pptTocPage = pptTocPage == null ? 0 : pptTocPage;
        pptEndingPage = pptEndingPage == null ? 0 : pptEndingPage;
        // 默认 tool：行为与加开关之前完全一致，不配这一项不会改变任何既有结果。
        pptMode = (pptMode == null || pptMode.isBlank()) ? "tool" : pptMode.strip().toLowerCase();
        // 默认 ollama：不配 provider 时行为与加这一层之前完全一致
        provider = (provider == null || provider.isBlank()) ? "ollama" : provider.strip().toLowerCase();
        // key 优先取配置，其次环境变量；两头都没有就留空，由客户端在真正调用时报错，
        // 而不是启动即失败——否则只想跑本地模型的人会被一个用不到的 key 拦住启动。
        apiKey = resolveKey(apiKey);
        skillVariant = skillVariant == null ? "" : skillVariant.strip().toLowerCase();
             approvalMode = (approvalMode == null || approvalMode.isBlank())
                     ? "ask" : approvalMode.strip().toLowerCase();
    }

    private static String resolveKey(String fromConfig) {
        if (fromConfig != null && !fromConfig.isBlank()) return fromConfig.strip();
        for (String env : new String[]{"ZHIPU_API_KEY", "OPENAI_API_KEY", "GLM_API_KEY"}) {
            String v = System.getenv(env);
            if (v != null && !v.isBlank()) return v.strip();
        }
        return "";
    }
}
