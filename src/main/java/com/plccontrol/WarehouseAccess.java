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
    static final String COUNTS = API_PATH + "/counts";
    static final String ACTOR = "warehouseActor";
    static final String PRINCIPAL = "warehousePrincipal";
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
        var pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        boolean read = HttpMethod.GET.matches(request.getMethod()) || HttpMethod.HEAD.matches(request.getMethod());
        boolean reviewer = principal.hasRole(Access.WAREHOUSE_COUNT_REVIEWER);
        if ((COUNTS + "/{countId}/review").equals(pattern)) {
            if (!reviewer) throw new ApiError(403, "FORBIDDEN", "需要盘点审核权限");
        } else if (!principal.hasRole(Access.WAREHOUSE_KEEPER)
                && !(read && RECEIPT_TRACE.equals(pattern) && principal.hasRole(Access.PURCHASE_BUYER))
                && !(read && reviewer && (COUNTS.equals(pattern) || (COUNTS + "/{countId}").equals(pattern)
                    || (API_PATH + "/locations").equals(pattern)))) {
            throw new ApiError(403, "FORBIDDEN", "需要仓管权限");
        }
        request.setAttribute(ACTOR, principal.userId());
        request.setAttribute(PRINCIPAL, principal);
        return true;
    }
}
