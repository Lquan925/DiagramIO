package com.diagramio.config;

import static org.assertj.core.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.constructor.SafeConstructor;

class HttpBodyConfigTest {
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(HttpBodyProperties.class)
    static class Binding {}

    @Test void bindsDataSizeAndRejectsNonPositiveConfiguration() {
        var runner = new ApplicationContextRunner().withUserConfiguration(Binding.class);
        runner.withPropertyValues("app.http.max-request-body-size=256B").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(HttpBodyProperties.class).maxRequestBodySize().toBytes()).isEqualTo(256);
        });
        for (String value : new String[]{"0B", "-1B"}) {
            runner.withPropertyValues("app.http.max-request-body-size=" + value)
                    .run(context -> assertThat(context).hasFailed());
        }
    }

    @Test void customizerDocumentsOnlyBodyOperations() {
        var body = new io.swagger.v3.oas.models.Operation()
                .requestBody(new io.swagger.v3.oas.models.parameters.RequestBody())
                .responses(new io.swagger.v3.oas.models.responses.ApiResponses());
        var read = new io.swagger.v3.oas.models.Operation().responses(new io.swagger.v3.oas.models.responses.ApiResponses());
        var api = new io.swagger.v3.oas.models.OpenAPI().paths(new io.swagger.v3.oas.models.Paths()
                .addPathItem("/api/v1/test", new io.swagger.v3.oas.models.PathItem().post(body).get(read)));
        new OpenApiConfig().httpBodyLimitResponses().customise(api);
        assertThat(body.getResponses()).containsKey("413");
        assertThat(read.getResponses()).doesNotContainKey("413");
    }

    @Test @SuppressWarnings("unchecked")
    void openApiAndComposeYamlAreValidAndBodyOperationsDocument413() throws Exception {
        var options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        var yaml = new Yaml(new SafeConstructor(options));
        Map<String, Object> api = yaml.load(Files.readString(Path.of("docs/openapi.yaml")));
        Map<String, Map<String, Map<String, Object>>> paths = (Map<String, Map<String, Map<String, Object>>>) api.get("paths");
        int bodies = 0;
        for (var path : paths.values()) for (var operation : path.values()) {
            if (operation.containsKey("requestBody")) {
                assertThat((Map<String, Object>) operation.get("responses")).containsKey("413");
                bodies++;
            }
        }
        assertThat(bodies).isGreaterThan(5);
        for (String file : new String[]{"docker-compose.yml", "deploy/multi-instance/compose.yml"}) {
            assertThat((Object) yaml.load(Files.readString(Path.of(file)))).isNotNull();
        }
    }
}
