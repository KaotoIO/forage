package org.apache.camel.quarkus.test;

import org.apache.camel.impl.DefaultCamelContext;

/**
 * Stands in for the Camel Quarkus CamelContext: Forage recognizes Quarkus by the package of the CamelContext class.
 */
public class QuarkusLikeCamelContext extends DefaultCamelContext {

    public QuarkusLikeCamelContext() {
        // Not built: building would make Camel itself load the plugin
        super(false);
    }
}
