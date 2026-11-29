package com.okexalpha.client;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.okexalpha.config.OkxProperties;

/** 基于 JDK HttpClient 的实现（OKX 直连可用，无第三方依赖）。 */
@Component
public class JdkHttpTransport implements HttpTransport {

    private final HttpClient client;

    public JdkHttpTransport(OkxProperties properties) {
        // JDK HttpClient 默认把空闲连接留 1200 秒（jdk.httpclient.keepalive.timeout）。
        // OKX 侧关得更早，复用到「已被对端关闭」的连接时不会立刻报错，而是一路挂到 read-timeout；
        // 实测 /market/books 的失败请求 elapsed_ms 正好是 19999~20000（=okx.http.read-timeout-ms）。
        // 盘口是每 2 分钟一批的突发流量，批间空闲几分钟，正好踩到这个坑。
        // 把客户端侧空闲上限压到 30 秒，让连接由我们先关，就不会复用到死连接。
        if (System.getProperty(KEEPALIVE_TIMEOUT_PROPERTY) == null) {
            System.setProperty(KEEPALIVE_TIMEOUT_PROPERTY, String.valueOf(KEEPALIVE_TIMEOUT_SECONDS));
        }
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(properties.connectTimeoutMs()))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        this.readTimeout = Duration.ofMillis(properties.readTimeoutMs());
    }

    /** JDK HttpClient 空闲连接上限的系统属性名（秒）。 */
    static final String KEEPALIVE_TIMEOUT_PROPERTY = "jdk.httpclient.keepalive.timeout";

    /** 压到 30 秒：远大于单次请求耗时，又小于 OKX 侧的空闲关闭窗口。 */
    static final int KEEPALIVE_TIMEOUT_SECONDS = 30;
    private final Duration readTimeout;

    @Override
    public TransportResponse get(URI uri, Map<String, String> headers) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri).GET().timeout(readTimeout);
        headers.forEach(builder::header);
        HttpResponse<String> response = client.send(builder.build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new TransportResponse(response.statusCode(), response.body());
    }

    @Override
    public TransportResponse post(URI uri, Map<String, String> headers, String body)
            throws IOException, InterruptedException {
        return sendWithBody("POST", uri, headers, body);
    }

    @Override
    public TransportResponse put(URI uri, Map<String, String> headers, String body)
            throws IOException, InterruptedException {
        return sendWithBody("PUT", uri, headers, body);
    }

    private TransportResponse sendWithBody(String method, URI uri, Map<String, String> headers, String body)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(readTimeout)
                .method(method, HttpRequest.BodyPublishers.ofString(body == null ? "" : body, StandardCharsets.UTF_8));
        // 仅当调用方未提供 Content-Type 时补默认值：HttpRequest.Builder.header 是"追加"语义，
        // 之前无条件再追加一次会让请求带上两条 Content-Type，OKX 直接回 50006 Incorrect Content-Type。
        boolean hasContentType = headers.keySet().stream()
                .anyMatch(name -> "content-type".equalsIgnoreCase(name));
        if (!hasContentType) {
            builder.header("Content-Type", "application/json");
        }
        headers.forEach(builder::header);
        HttpResponse<String> response = client.send(builder.build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new TransportResponse(response.statusCode(), response.body());
    }
}
