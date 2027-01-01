package io.github.lunasaw.voglander.web.filter;

import org.apache.commons.lang3.StringUtils;
import org.springframework.http.MediaType;
import org.springframework.web.util.UrlPathHelper;

import jakarta.servlet.FilterConfig;
import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;

/**
 * Repeatable 过滤器
 * 
 * @author luna
 */
public class RepeatableFilter implements Filter
{
    private static final String VISION_TASKS = "/api/v1/vision/pipeline-tasks";
    private static final String VISION_TEMPLATES = "/api/v1/vision/pipeline-templates";

    // These JSON endpoints count the original bytes. Rebuilding the body from lines would discard CR/LF.
    private boolean readsRawBody(HttpServletRequest request) {
        if (!"POST".equals(request.getMethod())) return false;
        String path = UrlPathHelper.defaultInstance.getPathWithinApplication(request);
        return path.startsWith("/api/v1/vision/plugin-flows/")
            || path.equals(VISION_TASKS) || path.startsWith(VISION_TASKS + "/") || path.startsWith(VISION_TEMPLATES + "/");
    }

    @Override
    public void init(FilterConfig filterConfig) throws ServletException
    {

    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException
    {
        ServletRequest requestWrapper = null;
        if (request instanceof HttpServletRequest http
                && StringUtils.startsWithIgnoreCase(request.getContentType(), MediaType.APPLICATION_JSON_VALUE)
                && !readsRawBody(http))
        {
            requestWrapper = new RepeatedlyRequestWrapper(http, response);
        }
        if (null == requestWrapper)
        {
            chain.doFilter(request, response);
        }
        else
        {
            chain.doFilter(requestWrapper, response);
        }
    }

    @Override
    public void destroy()
    {

    }
}
