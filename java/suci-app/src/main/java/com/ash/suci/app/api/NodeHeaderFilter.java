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

/**
 * Every answer names the node that gave it ({@code Suci-Node}) and carries this node's cluster epoch ({@code Suci-Cluster-Epoch}): the
 * console shows the node, and refreshes its cluster map when it sees a newer epoch, so it learns of a member joining or leaving at once.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class NodeHeaderFilter extends OncePerRequestFilter {

    private final String node;
    private final ClusterView view;

    public NodeHeaderFilter(SuciConfig config, ClusterView view) {
        this.node = config.node().id();
        this.view = view;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        res.setHeader("Suci-Node", node);
        res.setHeader("Suci-Cluster-Epoch", Long.toString(view.epoch()));
        chain.doFilter(req, res);
    }
}
