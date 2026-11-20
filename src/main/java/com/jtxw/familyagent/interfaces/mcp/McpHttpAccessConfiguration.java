package com.jtxw.familyagent.interfaces.mcp;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Set;

/**
 * @Author: jtxw
 * @Date: 2026/11/20 14:12:37
 * @Description: 内嵌 MCP 的 HTTP 访问边界，限制通过本机或本机转发读取和写入家庭数据
 */
@Configuration(proxyBeanMethods = false)
public class McpHttpAccessConfiguration {
    /** 可用于 Host 和 Origin 的本机地址字面值，包含常见 IPv6 表示形式。 */
    private static final Set<String> LOOPBACK_HOSTS = Set.of("localhost", "127.0.0.1", "::1", "[::1]",
            "0:0:0:0:0:0:0:1", "[0:0:0:0:0:0:0:1]");

    /**
     * 将本机访问检查限制在 MCP 端点，保持网页及业务 REST 入口的访问方式。
     *
     * @param endpoint 当前 MCP HTTP 路径
     * @return 底层 Servlet 过滤器的注册信息
     */
    @Bean
    public FilterRegistrationBean<OncePerRequestFilter> mcpLoopbackAccess(
            @Value("${spring.ai.mcp.server.streamable-http.mcp-endpoint:/mcp}") String endpoint) {
        OncePerRequestFilter filter = new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                            FilterChain chain) throws ServletException, IOException {
                // 浏览器提供 Origin 时也必须来自本机，防止外部页面通过浏览器访问家庭工具。
                if (!isLoopbackAddress(request.getRemoteAddr()) || !isLocalHost(request.getServerName())
                        || !isLocalOrigin(request.getHeader("Origin"))) {
                    response.sendError(HttpServletResponse.SC_FORBIDDEN);
                    return;
                }
                chain.doFilter(request, response);
            }
        };
        FilterRegistrationBean<OncePerRequestFilter> registration = new FilterRegistrationBean<>(filter);
        registration.addUrlPatterns(endpoint);
        return registration;
    }

    /**
     * 校验容器解析出的对端 IP 地址。
     *
     * @param address 对端地址
     * @return 是否属于回环地址，地址无效时为 false
     */
    private static boolean isLoopbackAddress(String address) {
        try {
            return address != null && InetAddress.getByName(address).isLoopbackAddress();
        } catch (UnknownHostException exception) {
            return false;
        }
    }

    /**
     * 检查浏览器提供的来源。命令行及 MCP Host 可以省略 Origin。
     *
     * @param origin HTTP Origin 请求头，允许为空
     * @return 未提供 Origin 或属于本机 HTTP(S) 来源时为 true
     */
    private static boolean isLocalOrigin(String origin) {
        if (origin == null) {
            return true;
        }
        try {
            URI uri = URI.create(origin);
            return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && isLocalHost(uri.getHost()) && uri.getRawUserInfo() == null
                    && uri.getRawPath().isEmpty() && uri.getRawQuery() == null && uri.getRawFragment() == null;
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    /**
     * 按字面值判定本机主机名，外部域名不参与解析。
     *
     * @param host Host 或 Origin 中解析出的主机名
     * @return 是否为已知的本机主机名
     */
    private static boolean isLocalHost(String host) {
        return host != null && LOOPBACK_HOSTS.stream().anyMatch(host::equalsIgnoreCase);
    }
}
