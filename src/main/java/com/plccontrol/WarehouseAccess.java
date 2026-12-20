package com.plccontrol;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration(proxyBeanMethods = false)
class WarehouseAccess implements WebMvcConfigurer, HandlerInterceptor {
    static final String API_PATH = "/api/v1/warehouse";
    static final String RECEIPT_TRACE = API_PATH + "/receipts/{receiptId}/inbounds";
    static final String ACTOR = "warehouseActor";
    private final Access access;

    WarehouseAccess(Access access) {
        this.access = access;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns(API_PATH + "/**");
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!(handler instanceof HandlerMethod)) return true;
        var principal = access.principal(request.getHeader(HttpHeaders.AUTHORIZATION));
        boolean receiptTrace = RECEIPT_TRACE.equals(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE))
                && (HttpMethod.GET.matches(request.getMethod()) || HttpMethod.HEAD.matches(request.getMethod()));
        if (!principal.hasRole(Access.WAREHOUSE_KEEPER) && !(receiptTrace && principal.hasRole(Access.PURCHASE_BUYER))) {
            throw new ApiError(403, "FORBIDDEN", "需要仓管权限");
        }
        request.setAttribute(ACTOR, principal.userId());
        return true;
    }
}
