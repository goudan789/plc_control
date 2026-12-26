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
    static final String PRINCIPAL = "purchasePrincipal";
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
        var path = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (read && PurchaseReceipts.PREPARATION_PATH.equals(path)) {
            requireRole(principal, Access.PURCHASE_BUYER, "仅采购员可查看更正准备的仓库明细");
        }
        if (!read) requireWriter(endpoint, path, principal);
        request.setAttribute(ACTOR, principal.userId());
        request.setAttribute(PRINCIPAL, principal);
        return true;
    }

    private static void requireWriter(Class<?> endpoint, Object path, Access.Principal principal) {
        if (PurchaseReceipts.class.isAssignableFrom(endpoint)) {
            if (PurchaseReceipts.EDIT_PATH.equals(path) || PurchaseReceipts.SUBMIT_PATH.equals(path)) {
                // The receipt transaction checks the specific role against the locked state or saved submission.
                if (principal.hasRole(Access.PURCHASE_BUYER) || principal.hasRole(Access.PURCHASE_RECEIVER)) return;
                throw new ApiError(403, "FORBIDDEN", "需要收货或采购权限才能维护到货");
            }
            if (PurchaseReceipts.REVERSE_PATH.equals(path) || PurchaseReceipts.REVIEW_PATH.equals(path)
                    || PurchaseReceipts.PREPARATION_PATH.equals(path) || PurchaseReceipts.CANCEL_PREPARATION_PATH.equals(path)) {
                requireRole(principal, Access.PURCHASE_BUYER, "仅采购员可审核或撤销到货");
            } else {
                requireRole(principal, Access.PURCHASE_RECEIVER, "仅收货员可登记常规到货");
            }
        } else if ((PurchasePlans.API_PATH + PurchasePlans.REVIEW_PATH).equals(path)) {
            requireRole(principal, Access.PURCHASE_REVIEWER, "需要审核权限才能审核计划");
        } else {
            requireRole(principal, Access.PURCHASE_BUYER, "仅采购员可维护采购记录");
        }
    }

    private static void requireRole(Access.Principal principal, String role, String message) {
        if (!principal.hasRole(role)) throw new ApiError(403, "FORBIDDEN", message);
    }
}
