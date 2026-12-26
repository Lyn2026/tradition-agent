package local.tradition.tools;

import local.tradition.config.AgentProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * run_shell 的失败信号契约。
 *
 * <p>为什么值得单独测：命令跑在临时 .ps1 里，由 powershell.exe -File 执行，
 * 而 PowerShell **不会**把内部子进程的退出码当作自己的退出码。少了脚本末尾的
 * {@code exit $LASTEXITCODE}，python 崩溃也会返回 0——模型于是以为成功，
 * 实测连续 3 轮重写同一个脚本直到 MAX_STEPS 熔断。
 *
 * <p>这几条断言的真正含义是：工具返回给模型的字符串，必须在失败时**可被字符串匹配识别**，
 * 而不是要求模型自己从 "exit=1" 五个字符里读出失败。
 */
class ShellToolsTest {

    @TempDir
    Path tmp;

    private ShellTools tools() {
        AgentProperties props = new AgentProperties(null, null, 0, false, 0, 0, null, 0, null, 0,
                tmp.toString(), tmp.toString(), null, null, 0, 0, 0, 0, tmp.toString(), 0,
                "", 0, 0, "", 0,
                "tool", "ollama", "", "", "ask");
        return new ShellTools(new FileTools(props));
    }

    @Test
    @DisplayName("非零退出必须带 ERROR 前缀，而不是只回显 exit=3")
    void nonZeroExitIsError() {
        String out = tools().runShell("cmd /c exit 3");
        assertTrue(out.startsWith("ERROR: exit=3"), "实际返回：" + out);
        assertFalse(out.startsWith("exit=3"), "不能把失败伪装成普通输出");
    }

    @Test
    @DisplayName("零退出保持原样，不加 ERROR")
    void zeroExitIsNotError() {
        String out = tools().runShell("Write-Output hello-from-shell");
        assertTrue(out.startsWith("exit=0"), "实际返回：" + out);
        assertTrue(out.contains("hello-from-shell"));
        assertFalse(out.startsWith("ERROR:"), "成功不能误报失败");
    }

    @Test
    @DisplayName("子进程崩溃要被传出来：python 报错 → ERROR: exit=1")
    void childProcessCrashIsPropagated() {
        String out = tools().runShell("python -c \"1/0\"");
        assertTrue(out.startsWith("ERROR: exit="), "实际返回：" + out);
        assertTrue(out.contains("ZeroDivisionError"), "尾部必须保留真正的错误：" + out);
    }

    @Test
    @DisplayName("纯 cmdlet 脚本没有 LASTEXITCODE，不能被误判成失败")
    void pureCmdletScriptIsNotError() {
        String out = tools().runShell("$x = 1 + 1\nWrite-Output $x");
        assertTrue(out.startsWith("exit=0"), "实际返回：" + out);
    }

    @Test
    @DisplayName("cmdlet 跟在原生命令后面不会冲掉退出码：崩了之后 echo ok 仍然报 ERROR")
    void cmdletDoesNotResetExitCode() throws Exception {
        Path py = tmp.resolve("boom.py");
        Files.writeString(py, "raise RuntimeError('boom')\n", StandardCharsets.UTF_8);
        // 实测：echo 是 Write-Output 的别名（cmdlet），它不会改写 $LASTEXITCODE，
        // 所以 `python x.py; echo ok` 依然带着 python 的失败码。
        String out = tools().runShell("python \"" + py + "\"; echo ok");
        assertTrue(out.startsWith("ERROR: exit=1"), "实际返回：" + out);
        assertTrue(out.contains("RuntimeError"), "真正的错误要留在尾部：" + out);
    }

    @Test
    @DisplayName("残余风险：后面再调一个成功的原生命令，退出码会被覆盖（钉住已知缺陷）")
    void nativeCommandAfterCrashMasksExitCode() throws Exception {
        Path py = tmp.resolve("boom.py");
        Files.writeString(py, "raise RuntimeError('boom')\n", StandardCharsets.UTF_8);
        // 这是唯一会漏掉的写法：`cmd /c exit 0` 也是原生进程，它成功后 $LASTEXITCODE 被改成 0。
        // 断言"它现在识别不出来"，不是断言它正确——想兜住只能靠文本特征，而那个必然误判。
        String out = tools().runShell("python \"" + py + "\"; cmd /c exit 0");
        assertTrue(out.startsWith("exit=0"), "已知缺陷：这种情况会被当成成功。实际：" + out);
        assertTrue(out.contains("Traceback") || out.contains("RuntimeError"),
                "错误文本仍在输出里，只是没被判定为失败：" + out);
    }
}
