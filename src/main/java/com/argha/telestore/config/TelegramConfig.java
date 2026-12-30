package com.argha.telestore.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

@Configuration
public class TelegramConfig {

    @Value("${telegram.api-base-url:https://api.telegram.org}")
    private String apiBase;

    @Bean("telegramRestClient")
    public RestClient telegramRestClient(
            @Value("${telegram.bot-token}") String botToken) {

        return RestClient.builder()
                .baseUrl(apiBase + "/bot" + botToken)
                .build();
    }

    @Bean("telegramFileClient")
    public RestClient telegramFileClient(
            @Value("${telegram.bot-token}") String botToken) {

        return RestClient.builder()
                .baseUrl(apiBase + "/file/bot" + botToken)
                .build();
    }
}
