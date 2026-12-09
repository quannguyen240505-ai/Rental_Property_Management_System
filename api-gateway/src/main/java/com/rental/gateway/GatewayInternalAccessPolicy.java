package com.rental.gateway;

import java.net.URI;

import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.PathContainer;
import org.springframework.security.web.server.firewall.StrictServerWebExchangeFirewall;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

@Component
@Order(Ordered.LOWEST_PRECEDENCE - 1)
class GatewayInternalAccessPolicy implements GlobalFilter {
    private final StrictServerWebExchangeFirewall routedFirewall = new StrictServerWebExchangeFirewall();

    static Mono<Void> filterRequest(ServerWebExchange exchange, WebFilterChain chain) {
        // Spring Security's strict firewall checks the raw path before this filter runs.
        PathContainer path = exchange.getRequest().getPath().pathWithinApplication();
        return isInternal(path) ? forbidden(exchange) : chain.filter(exchange);
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        URI target = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR);
        // Check the downstream path after Gateway routing filters have run.
        if (target == null || target.getRawPath() == null) {
            return chain.filter(exchange);
        }
        if (isInternal(PathContainer.parsePath(target.getRawPath()))) {
            return forbidden(exchange);
        }
        var routed = exchange.mutate().request(request -> request.uri(target)).build();
        return routedFirewall.getFirewalledExchange(routed).flatMap(checked -> chain.filter(exchange));
    }

    private static boolean isInternal(PathContainer path) {
        var segments = path.elements().stream().filter(PathContainer.PathSegment.class::isInstance)
                .map(PathContainer.PathSegment.class::cast).map(PathContainer.PathSegment::valueToMatch)
                .limit(2).toList();
        if (segments.isEmpty()) {
            return false;
        }
        return "internal".equalsIgnoreCase(segments.getFirst())
                || (segments.size() == 2 && "oauth2".equalsIgnoreCase(segments.getFirst())
                        && ("token".equalsIgnoreCase(segments.get(1)) || "jwks".equalsIgnoreCase(segments.get(1))));
    }

    private static Mono<Void> forbidden(ServerWebExchange exchange) {
        exchange.getResponse().setStatusCode(HttpStatus.FORBIDDEN);
        return exchange.getResponse().setComplete();
    }
}
