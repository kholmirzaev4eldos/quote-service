import com.sun.net.httpserver.Filter;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.LongAdder;

public class App {

    public static String greeting() {
        String g = System.getenv("GREETING");
        return (g == null || g.isEmpty()) ? "Welcome" : g;
    }

    public static final List<String> QUOTES = List.of(
        "The only way to do great work is to love what you do.",
        "Stay hungry, stay foolish.",
        "Success is not final.",
        "Believe you can and you're halfway there.",
        "Simplicity is the ultimate sophistication."
    );

    public static String randomQuote() {
        return QUOTES.get(ThreadLocalRandom.current().nextInt(QUOTES.size()));
    }

    /** Prometheus metrics written by hand: one counter and one histogram. */
    static final class Metrics {
        static final double[] BOUNDS = {0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10};
        static final String[] LE = {"0.005", "0.01", "0.025", "0.05", "0.1", "0.25", "0.5", "1", "2.5", "5", "10"};

        static final class Histogram {
            final long[] buckets = new long[BOUNDS.length + 1]; // the last one is +Inf
            double sum;
            long count;

            synchronized void observe(double seconds) {
                int i = 0;
                while (i < BOUNDS.length && seconds > BOUNDS[i]) {
                    i++;
                }
                buckets[i]++;
                sum += seconds;
                count++;
            }

            synchronized void writeTo(StringBuilder sb, String labels) {
                long cumulative = 0;
                for (int i = 0; i < BOUNDS.length; i++) {
                    cumulative += buckets[i];
                    sb.append("http_request_duration_seconds_bucket{").append(labels)
                      .append(",le=\"").append(LE[i]).append("\"} ").append(cumulative).append('\n');
                }
                cumulative += buckets[BOUNDS.length];
                sb.append("http_request_duration_seconds_bucket{").append(labels)
                  .append(",le=\"+Inf\"} ").append(cumulative).append('\n');
                sb.append("http_request_duration_seconds_sum{").append(labels).append("} ")
                  .append(String.format(Locale.ROOT, "%.6f", sum)).append('\n');
                sb.append("http_request_duration_seconds_count{").append(labels).append("} ")
                  .append(count).append('\n');
            }
        }

        private final Map<String, LongAdder> requests = new ConcurrentHashMap<>();
        private final Map<String, Histogram> durations = new ConcurrentHashMap<>();

        Metrics() {
            // Start every known route at zero, so /metrics is never empty.
            for (String route : new String[] {"/", "/healthz", "/quote", "/metrics"}) {
                requests.computeIfAbsent("GET\t" + route + "\t200", k -> new LongAdder());
                durations.computeIfAbsent("GET\t" + route, k -> new Histogram());
            }
        }

        void observe(String method, String route, int code, double seconds) {
            requests.computeIfAbsent(method + "\t" + route + "\t" + code, k -> new LongAdder()).increment();
            durations.computeIfAbsent(method + "\t" + route, k -> new Histogram()).observe(seconds);
        }

        String render() {
            StringBuilder sb = new StringBuilder();
            sb.append("# HELP http_requests_total Total HTTP requests served.\n");
            sb.append("# TYPE http_requests_total counter\n");
            for (Map.Entry<String, LongAdder> e : new TreeMap<>(requests).entrySet()) {
                String[] k = e.getKey().split("\t");
                sb.append("http_requests_total{method=\"").append(k[0]).append("\",route=\"").append(k[1])
                  .append("\",code=\"").append(k[2]).append("\"} ").append(e.getValue().sum()).append('\n');
            }
            sb.append("# HELP http_request_duration_seconds How long requests took, in seconds.\n");
            sb.append("# TYPE http_request_duration_seconds histogram\n");
            for (Map.Entry<String, Histogram> e : new TreeMap<>(durations).entrySet()) {
                String[] k = e.getKey().split("\t");
                e.getValue().writeTo(sb, "method=\"" + k[0] + "\",route=\"" + k[1] + "\"");
            }
            return sb.toString();
        }
    }

    static final Metrics METRICS = new Metrics();

    /** The label is the ROUTE, never the raw URL: every other path is "unmatched". */
    static String routeOf(String path) {
        switch (path) {
            case "/":
            case "/healthz":
            case "/quote":
            case "/metrics":
                return path;
            default:
                return "unmatched";
        }
    }

    static String methodOf(String method) {
        switch (method) {
            case "GET":
            case "HEAD":
            case "POST":
            case "PUT":
            case "DELETE":
            case "OPTIONS":
                return method;
            default:
                return "OTHER";
        }
    }

    static final Filter METRICS_FILTER = new Filter() {
        @Override
        public void doFilter(HttpExchange ex, Chain chain) throws IOException {
            long start = System.nanoTime();
            try {
                chain.doFilter(ex);
            } finally {
                int code = ex.getResponseCode();
                METRICS.observe(methodOf(ex.getRequestMethod()), routeOf(ex.getRequestURI().getPath()),
                                code < 0 ? 500 : code, (System.nanoTime() - start) / 1e9);
            }
        }

        @Override
        public String description() {
            return "request metrics";
        }
    };

    private static void add(HttpServer server, String path, HttpHandler handler) {
        HttpContext context = server.createContext(path, handler);
        context.getFilters().add(METRICS_FILTER);
    }

    public static HttpServer start(int port) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        add(server, "/healthz", ex -> send(ex, 200, "OK"));
        add(server, "/quote", ex -> send(ex, 200, randomQuote()));
        add(server, "/metrics", ex -> {
            byte[] bytes = METRICS.render().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "text/plain; version=0.0.4; charset=utf-8");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        add(server, "/", ex -> {
            if (ex.getRequestURI().getPath().equals("/")) {
                send(ex, 200, greeting() + " to Random Quote API!");
            } else {
                send(ex, 404, "not found");
            }
        });
        server.start();
        return server;
    }

    private static void send(HttpExchange ex, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        ex.sendResponseHeaders(code, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    public static void main(String[] args) throws IOException {
        String env = System.getenv("PORT");
        int port = (env == null || env.isEmpty()) ? 8080 : Integer.parseInt(env);
        start(port);
        System.out.println("Listening on port " + port);
    }
}
