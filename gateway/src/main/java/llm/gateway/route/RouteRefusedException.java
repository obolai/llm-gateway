package llm.gateway.route;

/**
 * The planner could not produce any usable provider hop — unknown model, or
 * every candidate provider is unconfigured. The gateway surfaces this as a
 * 502 api_error; nothing was forwarded, so nothing is metered.
 */
public final class RouteRefusedException extends RuntimeException {

    public RouteRefusedException(String message) {
        super(message);
    }
}
