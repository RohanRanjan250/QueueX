package dev.queuex.auth;

import dev.queuex.common.Hmac;
import dev.queuex.config.QueueXProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/** Guards /admin/** with a shared admin key, compared in constant time. */
@Component
public class AdminInterceptor implements HandlerInterceptor {
    private final QueueXProperties props;

    public AdminInterceptor(QueueXProperties props) {
        this.props = props;
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) throws Exception {
        if (Hmac.equals(req.getHeader("X-Admin-Key"), props.adminKey())) return true;
        res.setStatus(401);
        res.setContentType("application/json");
        res.getWriter().write("{\"error\":\"UNAUTHORIZED\",\"message\":\"Admin key required\"}");
        return false;
    }
}
