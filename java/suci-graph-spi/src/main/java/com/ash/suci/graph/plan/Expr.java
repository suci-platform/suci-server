// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.plan;

import com.ash.suci.graph.model.Term;
import java.util.List;

/** A SPARQL expression, in Sūci's algebra. Functions are named by their SPARQL 1.1 name or IRI; providers list what they support. */
public sealed interface Expr permits Expr.Var, Expr.Const, Expr.Call, Expr.Exists {

    record Var(String name) implements Expr {
        public Var {
            if (name == null || !name.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                throw new IllegalArgumentException("bad variable name: " + name);
            }
        }
    }

    record Const(Term value) implements Expr {
    }

    /** An operator or function: {@code "="}, {@code "&&"}, {@code "regex"}, {@code "lang"}, {@code "xsd:dateTime"}, ... */
    record Call(String function, List<Expr> args) implements Expr {
        public Call {
            args = List.copyOf(args);
        }
    }

    /** {@code EXISTS} / {@code NOT EXISTS}: the inner pattern is scoped like every other pattern (the scope rewriter reaches it). */
    record Exists(QueryPlan pattern, boolean negated) implements Expr {
    }
}
