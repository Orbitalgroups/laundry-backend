package com.orbitals;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.servers.Server;
import java.util.List;
import org.springdoc.core.customizers.OperationCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.bind.annotation.RequestHeader;

@Configuration
class ApiDocumentation {
    private static final String BEARER = "bearerAuth";

    @Bean
    OpenAPI laundoraOpenApi() {
        return new OpenAPI()
            .info(new Info().title("Laundora API").version("v1")
                .description("Customer, rider, laundry, and Back Office endpoints. Start with GET /api/v1/configuration to check that the service responds."))
            .servers(List.of(new Server().url("/")))
            .components(new Components().addSecuritySchemes(BEARER, new SecurityScheme()
                .type(SecurityScheme.Type.HTTP).scheme("bearer")
                .description("Paste the token from POST /api/v1/auth/login.")));
    }

    @Bean
    OperationCustomizer documentSessionAuthorization() {
        return (operation, handler) -> {
            for (var parameter : handler.getMethodParameters()) {
                RequestHeader header = parameter.getParameterAnnotation(RequestHeader.class);
                if (header == null || !("Authorization".equalsIgnoreCase(header.name())
                    || "Authorization".equalsIgnoreCase(header.value()))) continue;
                operation.addSecurityItem(new SecurityRequirement().addList(BEARER));
                if (operation.getParameters() != null) {
                    operation.setParameters(operation.getParameters().stream()
                        .filter(item -> !"Authorization".equalsIgnoreCase(item.getName())).toList());
                }
                break;
            }
            return operation;
        };
    }
}
