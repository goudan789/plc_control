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
    static final String MATERIAL_REQUESTS = API_PATH + "/material-requests";
    static final String ISSUE_CORRECTIONS = API_PATH + "/issues/{issueId}/corrections";
    static final String MATERIAL_SPECIFICATIONS = "/material-specs";
    static final String STOCK_SUMMARY = "/stocks/summary";
    static final String ACTOR = "warehouseActor";
    static final String PRINCIPAL = "warehousePrincipal";
    private final Access access;
    private final WarehouseRequestScope requestScope;

    WarehouseAccess(Access access, WarehouseRequestScope requestScope) {
        this.access = access;
        this.requestScope = requestScope;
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
        boolean issueReviewer = principal.hasRole(Access.ISSUE_CORRECTION_REVIEWER);
        boolean stockView = read && ((API_PATH + MATERIAL_SPECIFICATIONS).equals(pattern) || (API_PATH + STOCK_SUMMARY).equals(pattern));
        boolean requester = principal.hasRole(Access.WAREHOUSE_REQUESTER) && (stockView || requesterEndpoint(pattern, read));
        if ((ISSUE_CORRECTIONS + "/{correctionId}/review").equals(pattern)) {
            if (!issueReviewer) throw new ApiError(403, "FORBIDDEN", "需要发料更正审核权限");
        } else if ((COUNTS + "/{countId}/review").equals(pattern)) {
            if (!reviewer) throw new ApiError(403, "FORBIDDEN", "需要盘点审核权限");
        } else if (!principal.hasRole(Access.WAREHOUSE_KEEPER)
                && !(read && RECEIPT_TRACE.equals(pattern) && principal.hasRole(Access.PURCHASE_BUYER))
                && !(read && reviewer && (COUNTS.equals(pattern) || (COUNTS + "/{countId}").equals(pattern)
                    || (API_PATH + "/locations").equals(pattern)))
                && !(read && issueReviewer && (MATERIAL_REQUESTS.equals(pattern)
                    || (MATERIAL_REQUESTS + "/{materialRequestId}").equals(pattern) || (MATERIAL_REQUESTS + "/departments").equals(pattern)
                    || (MATERIAL_REQUESTS + "/correction/{correctionId}").equals(pattern)))
                && !requester) {
            throw new ApiError(403, "FORBIDDEN", "需要仓管权限");
        }
        if (requester && stockView) requestScope.department(principal);
        request.setAttribute(ACTOR, principal.userId());
        request.setAttribute(PRINCIPAL, principal);
        return true;
    }

    private static boolean requesterEndpoint(Object pattern, boolean read) {
        if (MATERIAL_REQUESTS.equals(pattern)) return true;
        if (read) {
            return (MATERIAL_REQUESTS + "/{materialRequestId}").equals(pattern)
                    || (MATERIAL_REQUESTS + "/departments").equals(pattern);
        }
        return (MATERIAL_REQUESTS + "/{materialRequestId}/cancel").equals(pattern)
                || (MATERIAL_REQUESTS + "/{materialRequestId}/stop").equals(pattern);
    }
}
