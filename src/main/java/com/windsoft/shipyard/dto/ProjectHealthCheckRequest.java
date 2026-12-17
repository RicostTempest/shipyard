package com.windsoft.shipyard.dto;

import lombok.Data;
import javax.validation.constraints.Size;

/**
 * @author xiesong
 * @date 2026-11-18
 * @description 与运行实例关联分离的业务健康探针及日志绑定配置请求
 */
@Data
public class ProjectHealthCheckRequest {
    /** 发布服务器本机 HTTP(S) 就绪地址；空值使用 Docker HEALTHCHECK 或显示业务未检测。 */
    @Size(max = 2048)
    private String healthUrl;

    /** 服务器绝对日志文件路径；省略保留原绑定，空字符串解除文件绑定。 */
    @Size(max = 2048)
    private String logPath;
}
