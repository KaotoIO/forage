# Combining route policies

To run more than one policy on a route, list their names in the order you want Camel to call them. For example, for an `orders` route with a paired `standby` route, set these properties in `application.properties`.

```properties
forage.route.policy.orders.name=schedule,flip
forage.route.policy.orders.schedule.start-time=09:00
forage.route.policy.orders.schedule.stop-time=17:00
forage.route.policy.orders.schedule.timezone=UTC
forage.route.policy.orders.flip.paired-route=standby
forage.route.policy.orders.flip.initially-active=true
```

Forage calls `schedule` first and `flip` second for each route event, including shutdown, and at the beginning and end of each exchange. It skips unknown names and providers that fail to create a policy. If just one policy remains, Camel uses it directly.

## When policies conflict

Each callback receives the same route and, for exchange events, the same exchange. If two policies write the same exchange property in one callback, the second value wins. Changes to other properties remain in effect.

This order applies to the callbacks themselves. A later schedule check and an asynchronous flip can finish at different times. For example, a flip can restart a route that its schedule previously stopped. Putting `schedule` last does not guarantee that the route stays stopped outside its window.
