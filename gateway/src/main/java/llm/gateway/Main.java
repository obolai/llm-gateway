package llm.gateway;

import llm.contract.UsageJson;
import llm.gateway.body.DebugBodies;
import llm.gateway.enforce.Enforcement;
import llm.gateway.enforce.EnforcementConfig;
import llm.gateway.meter.UsagePublisher;
import llm.gateway.proxy.AnthropicProviderClient;
import llm.gateway.proxy.Providers;
import llm.gateway.redis.Resp2Client;
import llm.gateway.route.Breakers;
import llm.log.Log;
import llm.log.StartupFailures;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;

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
        GatewayConfig.EnforcementSettings enforcementSettings = config.enforcement();
        // The pool allocates no sockets until a first call borrows one, so the
        // counters' wiring comes up with the process, not with a connection.
        // One client for the whole process: the admission checks, the
        // post-response corrections, and the usage-event publishes all borrow
        // from the same pool, so Redis stays one pool's worth of sockets.
        Resp2Client redis = new Resp2Client(enforcementSettings.redisHost(),
                enforcementSettings.redisPort(), enforcementSettings.redisPoolSize(),
                Duration.ofMillis(enforcementSettings.redisReadTimeoutMs()));
        Enforcement enforcement = new Enforcement(redis, Clock.systemUTC(),
                new EnforcementConfig(enforcementSettings.budgetEstimateMicros()), metrics, log);
        // Usage events leave the process on the same Redis the counters live
        // on, bound so a stopped ledger consumer costs depth, not the request
        // — and borrowed with a bounded wait, so a black-holed Redis costs
        // counted drops instead of requests queued on the pool.
        UsagePublisher usagePublisher = new UsagePublisher(redis,
                Duration.ofMillis(enforcementSettings.usagePublishAcquireTimeoutMs()),
                UsageJson::serialize, metrics, log);
        HttpGatewayServer server;
        try {
            // One breaker set for the process: routing reads it, the admin
            // routes read and reset it — two sets would make the reset a lie.
            Breakers breakers = new Breakers(Clock.systemUTC());
            server = new HttpGatewayServer(config.port(),
                    new MessagesHandler(config.authSource(), config.registry(),
                            new Providers(config.providers()), new AnthropicProviderClient(),
                            breakers, metrics, enforcement,
                            usagePublisher::publish,
                            new DebugBodies(config.debugBodies(), config.debugBodyCapBytes()),
                            log),
                    new ModelsHandler(config.authSource(), config.registry(), log),
                    new AdminBreakersHandler(breakers, config.registry(), config.adminToken(), log),
                    metrics);
        } catch (IOException e) {
            throw failures.fail("cannot bind port " + config.port(), e);
        }
        log.info("listening", "port", config.port(), "providers", config.providerUrls());
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        Thread.currentThread().join();
    }
}
