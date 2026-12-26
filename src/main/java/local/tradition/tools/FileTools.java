package local.tradition.tools;

import local.tradition.config.AgentProperties;
import local.tradition.tool.AgentTool;
import local.tradition.tool.ToolParam;
import local.tradition.tool.ToolSideEffect;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * 文件类工具，全部限制在 agent.workspace-root 之内，越界直接报错回给模型。
 */
@Component
public class FileTools {

    private static final int MAX_LIST = 200;
    /** 单次 read_file 最多回多少字符。实测 32000 字符 = 17479 tokens，占 40960 窗口的 42.7%。 */
    private static final int MAX_READ_CHARS = 8_000;
    /** 不传 limit 时默认读多少行。按每行 44 字符估，约 6600 字符 / 3600 tokens。 */
    private static final int DEFAULT_LIMIT = 150;
    /** 超过这个大小拒绝整读，避免 readAllLines 把堆吃穿。 */
    private static final long MAX_FILE_BYTES = 8L * 1024 * 1024;
    /** 单行超过这个长度就截断（minified JSON、打包产物会有几万字符一行）。 */
    private static final int MAX_LINE_CHARS = 2_000;

    private final Path root;
    /** 只读白名单：技能目录要能被 read_file 读到，但绝不能被写。 */
    private final Path skillsRoot;

    public FileTools(AgentProperties props) {
        this.root = Paths.get(props.workspaceRoot()).toAbsolutePath().normalize();
        this.skillsRoot = Paths.get(props.skillsRoot()).toAbsolutePath().normalize();
        try {
            Files.createDirectories(root);
        } catch (IOException ignored) {
            // 目录建不出来时首次工具调用会给出明确错误，不阻塞启动
        }
    }

    @AgentTool(name = "list_dir", sideEffect= ToolSideEffect.READ,
            description = "列出目录下的文件和子目录。路径可写相对路径（相对工作区根目录）。用于了解工作区里有什么。")
    public String listDir(@ToolParam("目录路径，如 . 或 src/main") String path) {
        Path dir = resolveRead(path);
        if (!Files.isDirectory(dir)) {
            // 报错要带上两个合法根目录。实测模型会把 "skills" 写成 "sk" 这种残缺路径，
            // 只回一句"不是目录"它就会在同一个错路径上反复试，直到轮数耗尽。
            throw new IllegalArgumentException("不是目录：" + dir
                    + "。工作区根目录是 " + root + "（相对路径按它解析），技能目录是 " + skillsRoot + "（要用绝对路径）");
        }
        try (Stream<Path> s = Files.list(dir)) {
            List<Path> entries = s.sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase()))
                    .limit(MAX_LIST).toList();
            if (entries.isEmpty()) return "（空目录）";
            StringBuilder sb = new StringBuilder();
            for (Path p : entries) {
                sb.append(Files.isDirectory(p) ? "[DIR]  " : "[FILE] ").append(p.getFileName());
                if (Files.isRegularFile(p)) sb.append("  ").append(Files.size(p)).append(" B");
                sb.append('\n');
            }
            return sb.toString();
        } catch (IOException e) {
            throw new IllegalStateException("列目录失败：" + e.getMessage(), e);
        }
    }

    @AgentTool(name = "read_file",
            sideEffect= ToolSideEffect.READ,
            description = """
                    读取文本文件的指定行范围（UTF-8）。默认只读前 150 行，返回里会写明总行数和从哪里继续。
                    文件很长时不要一次读完：先读开头，再用 offset 跳到需要的段落。
                    单次返回受 8000 字符上限约束，被截断时会明确告诉你下一段的 offset。
                    修改文件前必须先读原文件。技能目录下的文件也可读。""")
    public String readFile(
            @ToolParam("文件路径，相对工作区根目录，或技能目录下的绝对路径") String path,
            @ToolParam(value = "起始行号，从 1 开始；不传或传 0 表示第 1 行", required = false) int offset,
            @ToolParam(value = "最多读取多少行，默认 150。要一次读完传一个大数（如 100000），但仍受 8000 字符上限约束",
                    required = false) int limit) {
        Path file = resolveRead(path);
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("文件不存在：" + file
                    + "。工作区根目录是 " + root + "，技能目录是 " + skillsRoot + "（技能文件要用绝对路径）。"
                    + "路径不确定时先用 list_dir 确认。");
        }

        long size;
        try {
            size = Files.size(file);
        } catch (IOException e) {
            throw new IllegalStateException("读取文件失败：" + e.getMessage(), e);
        }
        if (size > MAX_FILE_BYTES) {
            throw new IllegalArgumentException("文件过大（" + (size / 1024 / 1024) + " MB，上限 "
                    + (MAX_FILE_BYTES / 1024 / 1024) + " MB）。请用 run_shell 配合 head/tail/grep 只取需要的片段。");
        }

        List<String> all;
        try {
            all = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读文件失败：" + e.getMessage(), e);
        }
        int total = all.size();
        if (total == 0) return "（空文件，0 行）";

        int from = offset <= 0 ? 1 : offset;
        if (from > total) {
            return "文件共 " + total + " 行，offset=" + from + " 超出范围（行号从 1 开始）";
        }
        int want = limit <= 0 ? DEFAULT_LIMIT : limit;
        int to = (int) Math.min((long) total, (long) from + want - 1);

        StringBuilder body = new StringBuilder();
        int used = 0;
        int last = from - 1;
        for (int i = from - 1; i < to; i++) {
            String line = all.get(i);
            if (line.length() > MAX_LINE_CHARS) {
                line = line.substring(0, MAX_LINE_CHARS) + "…[本行共 " + line.length() + " 字符]";
            }
            if (used + line.length() + 1 > MAX_READ_CHARS) break;
            body.append(line).append('\n');
            used += line.length() + 1;
            last = i + 1;
        }
        if (last < from) {
            return "第 " + from + " 行单行内容就超过 " + MAX_READ_CHARS
                    + " 字符上限，无法按行读取。请用 run_shell 配合 cut / head -c 取片段。";
        }

        StringBuilder out = new StringBuilder();
        out.append("[第 ").append(from).append('-').append(last)
                .append(" 行 / 共 ").append(total).append(" 行]\n");
        out.append(body);
        out.append(last < total
                ? "[未读完，用 offset=" + (last + 1) + " 继续]"
                : "[已到文件末尾]");
        return out.toString();
    }

    @AgentTool(name = "write_file",
            sideEffect= ToolSideEffect.WRITE,
            description = "把内容写入文本文件（UTF-8），父目录不存在会自动创建，文件已存在则整体覆盖。")
    public String writeFile(
            @ToolParam("文件路径，可写相对路径（相对工作区根目录）") String path,
            @ToolParam("要写入的完整文本内容") String content) {
        Path file = resolve(path);
        try {
            if (file.getParent() != null) Files.createDirectories(file.getParent());
            Files.writeString(file, content == null ? "" : content, StandardCharsets.UTF_8);
            // F2：以前只回 root.relativize(file)，它会显示成 "workspace\step3\a.txt"，
            // 看着像"根目录下的 step3"，实际是"根目录下再套一层 workspace"。审批时人要核对
            // "到底写到哪了"，这种文案等于让人确认一句他自己也不确定的话。绝对路径没有歧义。
            return "已写入 " + file + "（" + Files.size(file) + " B；相对工作区 " + root.relativize(file) + "）";
        } catch (IOException e) {
            throw new IllegalStateException("写文件失败：" + e.getMessage(), e);
        }
    }

    /** 相对路径按工作区解析，绝对路径必须落在工作区内。写操作只认这里。 */
    private Path resolve(String raw) {
        if (raw == null || raw.isBlank()) raw = ".";
        Path p = Paths.get(raw);
        Path abs = (p.isAbsolute() ? p : root.resolve(stripRedundantRoot(p))).toAbsolutePath().normalize();
        if (!abs.startsWith(root)) {
            throw new SecurityException("路径越界，工作区根目录是 " + root);
        }
        return abs;
    }

    /**
     * 剥掉"首段与工作区根目录同名"的那一层。
     *
     * <p>F2（真机踩到）：系统提示里告诉模型"工作区根目录 = …\traditionagent\workspace"，
     * 于是模型给的是 "workspace/step3/a.txt"。直接 root.resolve 就落成
     * workspace\workspace\step3\a.txt —— 文件写到了没人会去看的地方，而工具回执还像在根下。
     * 这里只剥一次、只对相对路径、且要求剥完还剩内容（"workspace" 这种单段路径是合法的目录名，不动它）。
     */
    private Path stripRedundantRoot(Path rel) {
        Path name = root.getFileName();
        if (name == null || rel.getNameCount() < 2) return rel;
        if (!rel.getName(0).toString().equalsIgnoreCase(name.toString())) return rel;
        Path stripped = rel.subpath(1, rel.getNameCount());
        return stripped.getNameCount() == 0 ? rel : stripped;
    }

    /** 读操作：工作区 + 技能目录都放行，其余一律拒绝。 */
    private Path resolveRead(String raw) {
        if (raw == null || raw.isBlank()) raw = ".";
        Path p = Paths.get(raw);
        Path abs = (p.isAbsolute() ? p : root.resolve(stripRedundantRoot(p))).toAbsolutePath().normalize();
        if (abs.startsWith(root) || abs.startsWith(skillsRoot)) {
            return abs;
        }
        throw new SecurityException("路径越界，只能读工作区（" + root + "）或技能目录（" + skillsRoot + "）");
    }

    public Path root() {
        return root;
    }
}
