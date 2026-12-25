package com.umameats.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI orderOpenAPI() {
        return new OpenAPI()
                .info(new Info()
                        .title("UmaMeats Order API")
                        .description("Order hub for the UmaMeats platform: orders, pricing, payment/delivery event integration, notifications, and support/delivery chat streaming.")
                        .version("0.0.1-SNAPSHOT"));
    }
}
