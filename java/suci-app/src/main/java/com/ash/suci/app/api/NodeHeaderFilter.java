// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.api;

import com.ash.suci.core.config.SuciConfig;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Every answer names the node that gave it ({@code Suci-Node}): the console shows it and its cluster client uses it. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class NodeHeaderFilter extends OncePerRequestFilter {

    private final String node;

    public NodeHeaderFilter(SuciConfig config) {
        this.node = config.node().id();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        res.setHeader("Suci-Node", node);
        chain.doFilter(req, res);
    }
}
