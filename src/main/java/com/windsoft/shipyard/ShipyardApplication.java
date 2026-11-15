package com.windsoft.shipyard;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * @author xiesong
 * @date 2026-11-15
 * @description Shipyard 发布工坊服务端启动入口
 */
@SpringBootApplication
@MapperScan("com.windsoft.shipyard.mapper")
public class ShipyardApplication {

    /**
     * 启动发布平台并加载运行环境配置。
     *
     * @param args Spring Boot 命令行参数
     */
    public static void main(String[] args) {
        SpringApplication.run(ShipyardApplication.class, args);
    }

}
