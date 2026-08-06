package dev.queuex.auth;

import dev.queuex.common.ApiException;
import dev.queuex.config.QueueXProperties;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/**
 * Resolves the caller from "Authorization: Bearer <session token>".
 * The X-Test-User shortcut for load tests works only when test auth is explicitly enabled.
 */
@Component
public class AuthUserResolver implements HandlerMethodArgumentResolver {
    private final TokenService tokens;
    private final QueueXProperties props;

    public AuthUserResolver(TokenService tokens, QueueXProperties props) {
        this.tokens = tokens;
        this.props = props;
    }

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return parameter.getParameterType().equals(AuthUser.class);
    }

    @Override
    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer mav,
                                  NativeWebRequest request, WebDataBinderFactory binderFactory) {
        String auth = request.getHeader("Authorization");
        if (auth != null && auth.startsWith("Bearer ")) {
            return tokens.verifySession(auth.substring(7).trim(), System.currentTimeMillis())
                    .map(AuthUser::new)
                    .orElseThrow(AuthUserResolver::unauthorized);
        }
        if (props.testAuthEnabled()) {
            String test = request.getHeader("X-Test-User");
            if (test != null && test.matches("\\d{1,15}")) return new AuthUser(Long.parseLong(test));
        }
        throw unauthorized();
    }

    private static ApiException unauthorized() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Log in first");
    }
}
