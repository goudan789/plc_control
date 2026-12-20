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

import java.util.Set;

@Configuration(proxyBeanMethods = false)
class PurchaseAccess implements WebMvcConfigurer, HandlerInterceptor {
    static final String ACTOR = "purchaseActor";
    private static final Set<String> VIEWERS = Set.of(Access.PURCHASE_BUYER, Access.PURCHASE_REVIEWER, Access.PURCHASE_RECEIVER);
    private final Access access;

    PurchaseAccess(Access access) {
        this.access = access;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/api/v1/purchase/suppliers/**", PurchasePlans.API_PATH + "/**",
                PurchaseContracts.API_PATH + "/**", PurchaseReceipts.API_PATH + "/**");
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!(handler instanceof HandlerMethod method)) return true;
        var endpoint = method.getBeanType();
        if (!Suppliers.class.isAssignableFrom(endpoint) && !PurchasePlans.class.isAssignableFrom(endpoint)
                && !PurchaseContracts.class.isAssignableFrom(endpoint) && !PurchaseReceipts.class.isAssignableFrom(endpoint)) return true;
        var principal = access.principal(request.getHeader(HttpHeaders.AUTHORIZATION));
        boolean read = HttpMethod.GET.matches(request.getMethod()) || HttpMethod.HEAD.matches(request.getMethod());
        if (read && principal.roles().stream().noneMatch(VIEWERS::contains)) {
            throw new ApiError(403, "FORBIDDEN", "仅采购角色可查看采购记录");
        }
        if (!read) {
            var pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
            boolean review = (PurchasePlans.API_PATH + PurchasePlans.REVIEW_PATH).equals(pattern);
            boolean receiving = PurchaseReceipts.class.isAssignableFrom(endpoint);
            boolean receiptReview = PurchaseReceipts.REVIEW_PATH.equals(pattern);
            String role = review ? Access.PURCHASE_REVIEWER
                    : receiving && !receiptReview ? Access.PURCHASE_RECEIVER : Access.PURCHASE_BUYER;
            if (!principal.hasRole(role)) {
                throw new ApiError(403, "FORBIDDEN", receiptReview ? "仅采购员可审核超量到货" : receiving ? "仅收货员可登记常规到货"
                        : review ? "需要审核权限才能审核计划" : "仅采购员可维护采购记录");
            }
        }
        request.setAttribute(ACTOR, principal.userId());
        return true;
    }
}
