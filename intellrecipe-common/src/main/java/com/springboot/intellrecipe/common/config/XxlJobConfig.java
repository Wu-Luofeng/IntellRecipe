package com.springboot.intellrecipe.common.config;

import com.xxl.job.core.executor.impl.XxlJobSpringExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * XXL-JOB 执行器装配。
 *
 * <p>
 * <b>这里装的是"执行器"（干活的），不是"调度中心"（发号施令的）。</b>
 * 调度中心是独立部署的一个 Web 服务（服务器上的 intellrecipe-xxljob 容器，8088 端口），
 * 执行器只是嵌在业务服务里的一个组件，启动后主动去调度中心注册自己，
 * 然后被动等待"到点了，跑一下 xxxHandler"这样的 HTTP 指令。
 * </p>
 *
 * <p>
 * <b>为什么两个条件注解都不能省：</b>
 * </p>
 * <ul>
 *   <li>{@code @ConditionalOnClass}：common 模块被所有服务依赖，但 xxl-job-core 只有 item /
 *       voucher 显式引入了。像 gateway 这种纯网关（WebFlux + Netty）如果被塞进一份
 *       xxl-job 的 netty 依赖，很容易跟 reactor-netty 打架。所以靠"类在不在 classpath"来决定生效与否，
 *       顺便让 common 里这份代码对没引入依赖的服务完全透明。</li>
 *   <li>{@code @ConditionalOnProperty}：显式开关，默认不开。原因是一旦执行器起来就会去连调度中心，
 *       本地断网调试、或者临时只想跑个单元测试时，不该被这个后台线程拖着一直重连。</li>
 * </ul>
 *
 * <p>
 * <b>一个必须知道的代价：</b>任务从 {@code @Scheduled} 迁到 {@code @XxlJob} 之后，
 * 触发权就完全交给了调度中心。调度中心挂了 / 执行器没注册上，任务就是<b>不跑</b>，
 * 不会再像本地定时那样"只要进程活着就会转"。这是用集中式调度换来的确定性代价，
 * 所以调度中心本身的可用性（重启策略、磁盘、数据库连接）要当成核心链路来对待。
 * </p>
 */
@Configuration
@ConditionalOnClass(XxlJobSpringExecutor.class)
@ConditionalOnProperty(prefix = "xxl.job", name = "enabled", havingValue = "true")
public class XxlJobConfig {

    private static final Logger log = LoggerFactory.getLogger(XxlJobConfig.class);

    /** 调度中心地址，例如 http://127.0.0.1:8088/xxl-job-admin */
    @Value("${xxl.job.admin.addresses}")
    private String adminAddresses;

    /** 执行器与调度中心之间的通信令牌，两边必须一致，否则注册被拒 */
    @Value("${xxl.job.access-token:}")
    private String accessToken;

    /** 执行器名（AppName）。同一个服务的多个实例配同一个名字，调度中心按它做路由与故障转移 */
    @Value("${xxl.job.executor.appname}")
    private String appname;

    /** 手动指定注册地址，一般留空（留空则由下面的 ip + port 自动拼） */
    @Value("${xxl.job.executor.address:}")
    private String address;

    /**
     * 执行器对外暴露的 IP（关键配置）。
     * <p>
     * 执行器会把自己的地址上报给调度中心，调度中心之后再反过头来调这个地址下发任务。
     * 本项目调度中心跑在 Docker 容器里、业务服务跑在宿主机上，宿主机有 10.1.0.15（云内网）、
     * 172.17.0.1、172.18.0.1 好几个地址，自动探测很可能挑中一个容器路由不到的，
     * 表现就是"注册上了，但一调度就连接超时"。所以这里显式写死成 docker_default 网桥的网关地址
     * （172.18.0.1），容器视角下这就是宿主机。
     * </p>
     */
    @Value("${xxl.job.executor.ip:}")
    private String ip;

    /** 执行器内嵌服务端口，同一台机器上的多个服务必须错开 */
    @Value("${xxl.job.executor.port}")
    private int port;

    /** 执行器本地日志目录（调度中心页面上点"执行日志"看到的内容就来自这里） */
    @Value("${xxl.job.executor.logpath:./logs/xxl-job}")
    private String logPath;

    /** 执行日志保留天数 */
    @Value("${xxl.job.executor.logretentiondays:7}")
    private int logRetentionDays;

    @Bean
    public XxlJobSpringExecutor xxlJobSpringExecutor() {
        log.info("[XXL-JOB] 初始化执行器：appname={}, admin={}, ip={}, port={}",
                appname, adminAddresses, ip.isEmpty() ? "(自动探测)" : ip, port);
        XxlJobSpringExecutor executor = new XxlJobSpringExecutor();
        executor.setAdminAddresses(adminAddresses);
        executor.setAccessToken(accessToken);
        executor.setAppname(appname);
        executor.setAddress(address);
        executor.setIp(ip);
        executor.setPort(port);
        executor.setLogPath(logPath);
        executor.setLogRetentionDays(logRetentionDays);
        return executor;
    }
}
