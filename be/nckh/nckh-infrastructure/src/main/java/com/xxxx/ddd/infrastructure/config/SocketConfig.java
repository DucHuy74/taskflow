package com.xxxx.ddd.infrastructure.config;

import com.corundumstudio.socketio.SocketIOServer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@Slf4j
public class SocketConfig {

    @Bean
    public SocketIOServer socketIOServer(@Value("${socketio.port:9092}") int port) {
        com.corundumstudio.socketio.Configuration config =
                new com.corundumstudio.socketio.Configuration();

        config.setHostname("0.0.0.0");
        config.setPort(port);
        config.setOrigin("*");

        return new SocketIOServer(config);
    }
}
