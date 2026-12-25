package io.kaoto.forage.policy.factory;

import java.util.List;
import org.apache.camel.Exchange;
import org.apache.camel.Route;
import org.apache.camel.RouteAware;
import org.apache.camel.RuntimeCamelException;
import org.apache.camel.StatefulService;
import org.apache.camel.spi.RoutePolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Invokes policies in configuration order on the same route and exchange.
 * Later policies see earlier changes and can overwrite them within a callback.
 */
final class CompositeRoutePolicy implements RoutePolicy {
    private static final Logger LOG = LoggerFactory.getLogger(CompositeRoutePolicy.class);
    private final List<RoutePolicy> policies;

    CompositeRoutePolicy(List<RoutePolicy> policies) {
        this.policies = List.copyOf(policies);
    }

    @Override
    public void onInit(Route route) {
        // Camel registers only the policy returned by the factory. Let it manage each delegate's services too.
        var context = route.getCamelContext();
        for (RoutePolicy policy : policies) {
            if (!context.hasService(policy)) {
                if (policy instanceof RouteAware aware) {
                    aware.setRoute(route);
                }
                try {
                    context.addService(policy);
                } catch (Exception e) {
                    throw RuntimeCamelException.wrapRuntimeCamelException(e);
                }
            }
            policy.onInit(route);
        }
    }

    @Override
    public void onStart(Route route) {
        for (RoutePolicy policy : policies) {
            policy.onStart(route);
        }
    }

    @Override
    public void onStop(Route route) {
        for (RoutePolicy policy : policies) {
            policy.onStop(route);
        }
    }

    @Override
    public void onSuspend(Route route) {
        for (RoutePolicy policy : policies) {
            policy.onSuspend(route);
        }
    }

    @Override
    public void onResume(Route route) {
        for (RoutePolicy policy : policies) {
            policy.onResume(route);
        }
    }

    @Override
    public void onRemove(Route route) {
        for (RoutePolicy policy : policies) {
            policy.onRemove(route);
        }
    }

    @Override
    public void onExchangeBegin(Route route, Exchange exchange) {
        notifyExchange(route, exchange, true);
    }

    @Override
    public void onExchangeDone(Route route, Exchange exchange) {
        notifyExchange(route, exchange, false);
    }

    private void notifyExchange(Route route, Exchange exchange, boolean begin) {
        // Match Camel's per-policy exchange handling even though Camel sees a single policy.
        for (RoutePolicy policy : policies) {
            try {
                if (policy instanceof StatefulService service && !service.isRunAllowed()) {
                    continue;
                }
                if (begin) {
                    policy.onExchangeBegin(route, exchange);
                } else {
                    policy.onExchangeDone(route, exchange);
                }
            } catch (Exception e) {
                LOG.warn(
                        "Ignoring exception from {} during {} on route {}",
                        policy,
                        begin ? "onExchangeBegin" : "onExchangeDone",
                        route.getId(),
                        e);
            }
        }
    }
}
