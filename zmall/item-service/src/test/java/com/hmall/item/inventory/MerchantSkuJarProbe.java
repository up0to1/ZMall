package com.hmall.item.inventory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.common.advice.CommonExceptionAdvice;
import com.hmall.item.controller.MerchantSkuStockController;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

public class MerchantSkuJarProbe {
    @EnableWebMvc
    static class ProbeMvc {
        @Bean TomcatServletWebServerFactory server() {
            var server = new TomcatServletWebServerFactory(0);
            server.setAddress(InetAddress.getLoopbackAddress());
            return server;
        }

        @Bean ServletRegistrationBean<DispatcherServlet> dispatcher(WebApplicationContext context) {
            return new ServletRegistrationBean<>(new DispatcherServlet(context), "/");
        }
    }

    public static void main(String[] args) throws Exception {
        try (var context = new AnnotationConfigServletWebServerApplicationContext()) {
            context.register(ProbeMvc.class, CommonExceptionAdvice.class);
            context.registerBean(MerchantSkuStockController.class, () -> new MerchantSkuStockController(null, null));
            context.refresh();
            URI uri = URI.create("http://127.0.0.1:" + context.getWebServer().getPort() + "/items/admin/stock/skus");
            var response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(uri).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            var json = new ObjectMapper();
            if (response.statusCode() != 401 || !json.readTree(response.body()).equals(
                    json.readTree("{\"code\":401,\"msg\":\"需要商家登录\",\"data\":null}"))) {
                throw new AssertionError("Unexpected unauthenticated SKU response: HTTP " + response.statusCode());
            }
            System.out.println("JAR HTTP probe passed: GET /items/admin/stock/skus -> 401");
        }
    }
}
