package local.tradition.tools;

import local.tradition.tool.AgentTool;
import local.tradition.tool.ToolParam;
import local.tradition.tool.ToolSideEffect;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 命令执行工具。工作目录固定在文件沙箱根目录，单条命令 60 秒超时。
 *
 * 两个踩过的坑，别再改回去：
 * 1. 命令必须落到临时 .ps1 再用 -File 执行。JDK 在 Windows 上按本地 ANSI 代码页
 *    拼命令行，中文参数直接变成乱码，powershell 会报 "Invalid parameter - <乱码>"。
 * 2. .ps1 用 UTF-8 **带 BOM** 写盘，否则 Windows PowerShell 5.1 按 ANSI 读，中文同样乱。
 */
@Component
public class ShellTools {

    private static final int TIMEOUT_SECONDS = 60;

    /** 给模型的正文上限。8000 字符实测约 4400 tokens，占 40960 窗口 11%，一次就把预算吃掉一成。 */
    private static final int MAX_OUTPUT_CHARS = 4_000;

    /** 头部：命令回显、表头、前几条记录。 */
    private static final int HEAD_CHARS = 2_600;

    /**
     * 尾部：错误信息、堆栈、最后几行结果。
     * 这是关键——构建失败时唯一的答案在最后一行，只留头部等于把最有用的一半扔掉，
     * 模型会以为"命令跑成功了但没输出"，然后重跑一遍。
     */
    private static final int TAIL_CHARS = 1_200;

    /**
     * 读取上限。原来是无上限 readAllBytes 之后才截断：
     * 一条 `Get-ChildItem -Recurse C:\` 或跑出几百 MB 日志的命令，
     * 会在截断发生之前先把堆吃穿，截断逻辑等于没写。
     */
    private static final int MAX_READ_BYTES = 4 * 1024 * 1024;

    private static final byte[] UTF8_BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

    private final FileTools fileTools;

    public ShellTools(FileTools fileTools) {
        this.fileTools = fileTools;
    }

    @AgentTool(name = "run_shell",
            sideEffect= ToolSideEffect.EXEC,
            description = "在工作区目录执行一段 PowerShell 脚本并返回输出（stdout+stderr 合并，60 秒超时）。"
                    + "输出超过 4000 字符时保留首 2600 + 末 1200 字符，中间省略；超过 4MB 会停止读取并终止命令。"
                    + "用于目录统计、批量文件处理、运行脚本等。要看大量文本请让命令写入文件，再用 read_file 分段读。")
    public String runShell(@ToolParam("要执行的 PowerShell 命令或脚本，允许多行") String command) {
        if (command == null || command.isBlank()) {
            throw new IllegalArgumentException("command 不能为空");
        }
        // 临时脚本放系统临时目录，不要落在工作区：否则 list_dir / run_shell 会把它们当成用户文件数进去
        Path tmpDir = Paths.get(System.getProperty("java.io.tmpdir"), "tradition-agent-scripts");
        Path script = null;
        try {
            Files.createDirectories(tmpDir);
            script = tmpDir.resolve("cmd-" + UUID.randomUUID().toString().substring(0, 8) + ".ps1");

            String body = "$ErrorActionPreference='Continue'\n"
                    + "[Console]::OutputEncoding=[System.Text.Encoding]::UTF8\n"
                    + "$OutputEncoding=[System.Text.Encoding]::UTF8\n"
                    + command + "\n"
                    // 退出码必须显式传出去。powershell.exe -File 只认脚本自身是否成功，
                    // 内部 python/java 进程失败不会让它返回非零：实测 `python -c "1/0"`
                    // 不加此行返回 0，加上后返回 1。少了这一行，工具永远在骗模型"成功"。
                    // 纯 cmdlet 脚本里 $LASTEXITCODE 为 $null，exit $null 等价 exit 0，不会误判。
                    + "exit $LASTEXITCODE\n";
            byte[] payload = body.getBytes(StandardCharsets.UTF_8);
            byte[] withBom = new byte[UTF8_BOM.length + payload.length];
            System.arraycopy(UTF8_BOM, 0, withBom, 0, UTF8_BOM.length);
            System.arraycopy(payload, 0, withBom, UTF8_BOM.length, payload.length);
            Files.write(script, withBom);

            // 用绝对路径起 powershell：相对名会被父进程 PATH 决定，
            // PATH 缺 WindowsPowerShell\v1.0 时 CreateProcess error=2（见 SysExe 注释）
            ProcessBuilder pb = new ProcessBuilder(
                    SysExe.powershell(), "-NoProfile", "-NonInteractive",
                    "-ExecutionPolicy", "Bypass", "-File", script.toString());
            pb.directory(fileTools.root().toFile());
            pb.redirectErrorStream(true);

            Process proc = pb.start();
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream(64 * 1024);
            java.util.concurrent.atomic.AtomicBoolean overflow = new java.util.concurrent.atomic.AtomicBoolean(false);

            // 读管道必须放在独立线程，三件事同时成立才行：
            // 1. 管道缓冲区只有几十 KB，不持续读会把子进程堵死在 write 上；
            // 2. 但如果在主线程读，read 会一直阻塞到进程结束，下面的超时判断拿不到控制权
            //    ——实测 `Start-Sleep 90` 在 60s 超时配置下跑了 90343ms 才返回 exit=0，
            //    也就是说超时逻辑此前从未真正生效过；
            // 3. 读满上限要能主动停，否则几百 MB 输出会把堆吃穿。
            Thread reader = new Thread(() -> {
                try (InputStream in = proc.getInputStream()) {
                    byte[] b = new byte[8192];
                    int n;
                    while ((n = in.read(b)) != -1) {
                        synchronized (buf) {
                            int room = MAX_READ_BYTES - buf.size();
                            if (room <= 0) {
                                overflow.set(true);
                                break;
                            }
                            buf.write(b, 0, Math.min(n, room));
                        }
                    }
                } catch (Exception ignored) {
                    // 进程被强杀时这里会抛，属正常路径
                }
            }, "shell-reader");
            reader.setDaemon(true);
            reader.start();

            long deadline = System.currentTimeMillis() + TIMEOUT_SECONDS * 1000L;
            boolean finished = false;
            while (System.currentTimeMillis() < deadline) {
                if (proc.waitFor(100, TimeUnit.MILLISECONDS)) {
                    finished = true;
                    break;
                }
                // 输出已超上限就没必要再等它跑完
                if (overflow.get()) break;
            }

            if (!finished) proc.destroyForcibly();
            reader.join(3_000);

            byte[] raw;
            synchronized (buf) {
                raw = buf.toByteArray();
            }
            String output = decode(raw);

            if (!finished && !overflow.get()) {
                // 超时时也别把已收到的输出全丢掉：能跑到超时说明它一直在输出，尾部信息有价值
                return "ERROR: 命令超时（>" + TIMEOUT_SECONDS + "s）已终止\n[超时前收到 "
                        + output.length() + " 字符，以下为末尾部分]\n" + tail(output);
            }
            int code = finished ? proc.exitValue() : -1;
            String cleaned = output.replace("\uFEFF", "");
            String out = cleaned.isBlank() ? "（无输出）" : cleaned.strip();
            String shown = clip(out);
            if (overflow.get()) {
                shown = "[输出超过 " + (MAX_READ_BYTES / 1024 / 1024)
                        + "MB，已停止读取并终止命令，以下只是前 " + (MAX_READ_BYTES / 1024 / 1024) + "MB 内的部分]\n" + shown;
            }
            // 非零退出显式标成失败。只拼 "exit=1" 时，模型得自己从这几个字符里读出"失败了"，
            // 3B 实测不会这么做：连续 3 轮把崩溃当成功，一直重写脚本直到 MAX_STEPS 熔断。
            // 注意 exit=0 仍不保证成功——脚本里 `a.py; echo ok` 会把退出码冲成 0，
            // 这一层只兜得住"退出码可信"的情况，别把它当成万能判定。
            if (code != 0) {
                return "ERROR: exit=" + code + "\n" + shown;
            }
            return "exit=0\n" + shown;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "ERROR: 命令执行被中断";
        } catch (Exception e) {
            return "ERROR: 命令执行失败：" + e.getMessage();
        } finally {
            if (script != null) {
                try {
                    Files.deleteIfExists(script);
                } catch (Exception ignored) {
                    // 临时脚本删不掉不影响本次结果
                }
            }
        }
    }

    /**
     * 头尾双保留截断。
     *
     * <p>为什么不做单边截断：命令输出的信息量两头最高——头部是表头和回显，尾部是错误和结论，
     * 中间才是可以牺牲的明细。只留头部会让"编译失败"变成"看起来正常但没内容"。
     *
     * <p>末尾的提示是刻意的：run_shell 不能像 read_file 那样重新调用（重跑有副作用），
     * 所以必须把"要看中间部分"的旁路指成"落盘 + read_file 分段读"，否则模型会直接重跑一遍命令。
     */
    private static String clip(String s) {
        if (s.length() <= MAX_OUTPUT_CHARS) return s;
        int omitted = s.length() - HEAD_CHARS - TAIL_CHARS;
        return s.substring(0, HEAD_CHARS)
                + "\n\n...[中间省略 " + omitted + " 字符]...\n\n"
                + s.substring(s.length() - TAIL_CHARS)
                + "\n\n[本次输出共 " + s.length() + " 字符，已保留首 " + HEAD_CHARS + " + 末 " + TAIL_CHARS + "]"
                + "\n[需要中间部分时：把命令改成写入文件（例如 ... > out.txt），再用 read_file 的 offset/limit 分段读；"
                + "不要重复执行同一条命令]";
    }

    /** 取末尾片段，给超时分支用。 */
    private static String tail(String s) {
        String t = s.replace("\uFEFF", "").strip();
        if (t.length() <= TAIL_CHARS) return t;
        return "...[前 " + (t.length() - TAIL_CHARS) + " 字符省略]\n" + t.substring(t.length() - TAIL_CHARS);
    }

    /**
     * 输出解码：正常情况下脚本里的 OutputEncoding 生效，输出是 UTF-8；
     * 但语法错误是在脚本执行前抛的，那批 stderr 走 Windows 本地代码页（中文环境为 GBK），
     * 所以先按 UTF-8 严格解码，失败再回退 GBK。
     */
    private static String decode(byte[] raw) {
        CharsetDecoder strict = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return strict.decode(ByteBuffer.wrap(raw)).toString();
        } catch (Exception e) {
            return new String(raw, Charset.forName("GBK"));
        }
    }
}
