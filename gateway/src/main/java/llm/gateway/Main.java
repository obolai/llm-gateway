package llm.gateway;

import llm.contract.UsageJson;
import llm.gateway.proxy.AnthropicProviderClient;
import llm.gateway.proxy.Providers;
import llm.gateway.route.Breakers;
import llm.log.Log;
import llm.log.StartupFailures;

import java.io.IOException;
import java.time.Clock;

/**
 * The gateway process: an Anthropic-compatible front door for the model
 * fleet. Serves /v1/messages by authenticating a virtual key, resolving
 * the requested model through the registry, forwarding to a provider
 * with at most one failover hop, and streaming the provider's bytes back
 * untouched while metering usage.
 */
public final class Main {

    public static void main(String[] args) throws Exception {
        StartupFailures failures = new StartupFailures("gateway");
        Log log = failures.loggerFor(System.getenv("LOG_LEVEL"));
        GatewayConfig config = GatewayConfig.load(System.getenv(), log, failures);
        Metrics metrics = new Metrics();
        HttpGatewayServer server;
        try {
            server = new HttpGatewayServer(config.port(),
                    new MessagesHandler(config.authSource(), config.registry(),
                            new Providers(config.providers()), new AnthropicProviderClient(),
                            new Breakers(Clock.systemUTC()), metrics,
                            event -> System.out.println(UsageJson.serialize(event)),
                            log),
                    metrics);
        } catch (IOException e) {
            throw failures.fail("cannot bind port " + config.port(), e);
        }
        log.info("listening", "port", config.port(), "providers", config.providerUrls());
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        Thread.currentThread().join();
    }
}
