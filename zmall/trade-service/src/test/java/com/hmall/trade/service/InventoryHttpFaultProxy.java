package com.hmall.trade.service;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Real loopback reverse proxy: drain a committed upstream reply, then close downstream without headers. */
final class InventoryHttpFaultProxy implements AutoCloseable {
    private final HttpServer server;
    private final ExecutorService executor=Executors.newCachedThreadPool();
    private final HttpClient client=HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(3)).build();
    private final AtomicReference<String> drop=new AtomicReference<>();
    final AtomicInteger dropped=new AtomicInteger();
    InventoryHttpFaultProxy(String upstream) throws Exception {
        if(!upstream.matches("http://127\\.0\\.0\\.1:[0-9]+")) throw new IllegalArgumentException("Loopback only");
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0); server.setExecutor(executor);
        server.createContext("/",exchange->{
            byte[] body=exchange.getRequestBody().readAllBytes();
            var request=HttpRequest.newBuilder(URI.create(upstream+exchange.getRequestURI())).timeout(java.time.Duration.ofSeconds(15));
            Set<String> restricted=Set.of("host","content-length","connection","transfer-encoding","upgrade","http2-settings");
            exchange.getRequestHeaders().forEach((key,values)->{if(!restricted.contains(key.toLowerCase(java.util.Locale.ROOT)))
                values.forEach(value->request.header(key,value));});
            request.method(exchange.getRequestMethod(),HttpRequest.BodyPublishers.ofByteArray(body));
            try {
                HttpResponse<byte[]> response=client.send(request.build(),HttpResponse.BodyHandlers.ofByteArray());
                String token=drop.get();
                String candidate=exchange.getRequestURI()+" "+new String(body,StandardCharsets.UTF_8);
                if(token!=null && response.statusCode()<300 && candidate.contains(token) && drop.compareAndSet(token,null)) {
                    dropped.incrementAndGet(); exchange.close(); return;
                }
                exchange.sendResponseHeaders(response.statusCode(),response.body().length==0?-1:response.body().length);
                if(response.body().length>0) exchange.getResponseBody().write(response.body());
            } catch(InterruptedException error) { Thread.currentThread().interrupt(); exchange.close(); }
            finally { exchange.close(); }
        }); server.start();
    }
    String url(){return "http://127.0.0.1:"+server.getAddress().getPort();}
    void dropNextSuccessfulReplyContaining(String token){drop.set(token);}
    @Override public void close(){server.stop(0);executor.shutdownNow();}
}
