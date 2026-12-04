package com.qymusic.config;

import io.swagger.v3.oas.models.ExternalDocumentation;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Contact;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.info.License;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class OpenAPIConfig {

    @Bean
    public OpenAPI openAPI() {
        return new OpenAPI()
                .info(new Info()
                        .title("QY MUSIC")
                        .version("1.0.0")
                        .description("QY MUSIC后端接口")
                        .contact(new Contact()
                                .name("jiangdongyu")
                                .email("jiangdongyu54@gmail.com"))
                        .license(new License()
                                .name("Apache 2.0")
                                .url("https://www.apache.org/licenses/LICENSE-2.0"))
                ).externalDocs(new ExternalDocumentation()
                        .description("文档说明")
                        .url("https://github.com/Justin-QY/QY-MUSIC"));
    }

}
