package ru.bank.risk;

import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import java.net.http.HttpClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import ru.bank.config.AppProperties;

/**
 * Клиент к ML-сервису: POST {url}/v1/score. Жёсткие таймауты + circuit breaker (resilience4j, имя "antifraud").
 * Любая ошибка поднимается наверх: RiskEngine сам решает, как деградировать (правила без модели).
 * Включается при app.antifraud.mode=http.
 */
@Component
@ConditionalOnProperty(prefix = "app.antifraud", name = "mode", havingValue = "http")
public class HttpAntifraudClient implements AntifraudClient {

    private final RestClient client;

    public HttpAntifraudClient(AppProperties props, RestClient.Builder builder) {
        AppProperties.Antifraud cfg = props.antifraud();
        HttpClient http = HttpClient.newBuilder().connectTimeout(cfg.timeout()).build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(cfg.timeout());
        this.client = builder.baseUrl(cfg.url()).requestFactory(factory).build();
    }

    @Override
    @CircuitBreaker(name = "antifraud")
    public AntifraudResponse score(AntifraudRequest request) {
        return client.post()
                .uri("/v1/score")
                .body(request)
                .retrieve()
                .body(AntifraudResponse.class);
    }
}
