package llm.gateway.proxy;

import java.io.InputStream;
import java.net.URI;
import java.util.Map;

/** Southbound send. The body bytes are opaque (spec D7). */
public interface ProviderClient {

    ProviderResult send(URI endpoint, byte[] body, Map<String, String> forwardHeaders);
}
