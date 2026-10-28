package llm.gateway.proxy;

import java.io.InputStream;
import java.util.Map;
import java.util.List;

public record ProviderResult(int status, Map<String, List<String>> headers, InputStream body) {
}
