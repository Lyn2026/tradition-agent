package local.tradition.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Configuration
public class AgentAsyncConfig {
    @Bean(destroyMethod = "close")
    public ExecutorService agentPool() {
        // 每个任务一条虚拟线程：不用设核心数，也不该设队列（队列会把"并发 run"变成"排队 run"）
        return Executors.newVirtualThreadPerTaskExecutor();
    }
}