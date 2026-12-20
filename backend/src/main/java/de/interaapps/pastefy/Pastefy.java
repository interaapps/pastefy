package de.interaapps.pastefy;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.google.gson.Gson;
import de.interaapps.pastefy.ai.PasteAI;
import de.interaapps.pastefy.ai.PasteAIInfoService;
import de.interaapps.pastefy.analytics.AnalyticsService;
import de.interaapps.pastefy.auth.*;
import de.interaapps.pastefy.auth.strategies.oauth2.OAuth2Strategy;
import de.interaapps.pastefy.auth.strategies.oauth2.providers.*;
import de.interaapps.pastefy.cli.PastefyCLI;
import de.interaapps.pastefy.controller.AppController;
import de.interaapps.pastefy.controller.HttpController;
import de.interaapps.pastefy.exceptions.*;
import de.interaapps.pastefy.helper.elastic.ElasticMigrator;
import de.interaapps.pastefy.jobs.BackgroundJobService;
import de.interaapps.pastefy.model.database.AuthKey;
import de.interaapps.pastefy.model.database.Paste;
import de.interaapps.pastefy.model.database.User;
import de.interaapps.pastefy.model.plugins.PastefyBackendPlugin;
import de.interaapps.pastefy.model.plugins.PastefyPlugin;
import de.interaapps.pastefy.model.responses.ExceptionResponse;
import io.minio.MinioClient;
import io.undertow.util.FileUtils;
import okhttp3.ConnectionPool;
import okhttp3.OkHttpClient;
import org.javawebstack.http.router.HTTPRouter;
import org.javawebstack.http.router.handler.RequestHandler;
import org.javawebstack.http.router.transformer.response.SerializedResponseTransformer;
import org.javawebstack.http.router.undertow.UndertowHTTPSocketServer;
import org.javawebstack.orm.ORM;
import org.javawebstack.orm.ORMConfig;
import org.javawebstack.orm.Repo;
import org.javawebstack.orm.connection.MySQL;
import org.javawebstack.orm.connection.SQL;
import org.javawebstack.orm.connection.SQLite;
import org.javawebstack.orm.connection.pool.MinMaxScaler;
import org.javawebstack.orm.connection.pool.SQLPool;
import org.javawebstack.orm.exception.ORMConfigurationException;
import org.javawebstack.orm.mapper.AbstractDataTypeMapper;
import org.javawebstack.webutils.config.Config;
import org.javawebstack.webutils.config.EnvFile;
import org.javawebstack.webutils.config.Mapping;
import org.javawebstack.webutils.config.MappingTryout;
import org.javawebstack.webutils.middleware.CORSPolicy;
import org.javawebstack.webutils.middleware.MultipartPolicy;
import org.javawebstack.webutils.middleware.RateLimitMiddleware;
import picocli.CommandLine;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;

import java.io.File;
import java.io.IOException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.logging.ConsoleHandler;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

public class Pastefy {

    private static Pastefy instance;
    private JedisPool redisPool;

    public static Pastefy getInstance() {
        return instance;
    }

    private final Config config;
    private Passport passport;
    private OAuth2Strategy oAuth2Strategy;
    private final HTTPRouter httpRouter;
    private boolean loginRequired = false;
    private boolean loginRequiredForRead = false;
    private boolean loginRequiredForCreate = false;
    private boolean publicPastesEnabled = false;

    private ElasticsearchClient elasticsearchClient;
    private MinioClient minioClient;

    private PasteAI pasteAI;
    private BackgroundJobService backgroundJobService;
    private PasteAIInfoService pasteAIInfoService;
    private AnalyticsService analyticsService;

    private String homeHTML;

    private final Map<String, PastefyPlugin> plugins = new HashMap<>();

    public final String[] INDEXES = new String[]{"pastefy_pastes"};
    private ArrayList<String> availableIndexes = new ArrayList<>();

    private ExecutorService executor = Executors.newFixedThreadPool(30);

    public Pastefy() {
        config = new Config();

        int cpu = Runtime.getRuntime().availableProcessors();

        UndertowHTTPSocketServer undertowHTTPSocketServer = new UndertowHTTPSocketServer();

        undertowHTTPSocketServer.setMaxThreads(Math.max(config.getInt("http.server.min.threads", 8), config.getInt("http.server.min.maxthreads", cpu * config.getInt("http.server.min.maxthreadscpumultiplier", 4))));

        httpRouter = new HTTPRouter(undertowHTTPSocketServer);

        initPlugins();

        setupConfig();
        setupPassport();
        setupModels();
        setupElastic();
        setupMinio();
        setupRedis();
        analyticsService = AnalyticsService.create(this);

        pasteAI = PasteAI.create(this);
        backgroundJobService = new BackgroundJobService(this);
        pasteAIInfoService = new PasteAIInfoService(this, backgroundJobService);
    }

    private void setupRedis() {
        if (!config.has("redis.host")) return;

        String host = config.get("redis.host");
        int port = config.getInt("redis.port", 6379);

        JedisPoolConfig poolConfig = new JedisPoolConfig();
        poolConfig.setMaxTotal(config.getInt("redis.pool.max", 128));
        poolConfig.setMaxIdle(config.getInt("redis.pool.maxidle", 64));
        poolConfig.setMinIdle(config.getInt("redis.pool.minidle", 16));
        poolConfig.setTestOnBorrow(config.get("redis.pool.textonborrow", "true").equalsIgnoreCase("true"));
        poolConfig.setTestWhileIdle(config.get("redis.pool.testwhileitdle", "true").equalsIgnoreCase("true"));
        poolConfig.setMinEvictableIdleTimeMillis(config.getInt("redis.pool.minevictableIdletimemillis", 60000));
        poolConfig.setTimeBetweenEvictionRunsMillis(config.getInt("redis.pool.timebetweenevictionrunsmillis", 30000));
        poolConfig.setNumTestsPerEvictionRun(-1);


        this.redisPool = new JedisPool(poolConfig, host, port, config.getInt("redis.pool.timeout", 1000));
    }

    private void setupMinio() {
        if (!config.has("minio.server") || !config.has("minio.access.key") || !config.has("minio.secret.key")) {
            return;
        }

        OkHttpClient httpClient = new OkHttpClient.Builder()
                .connectionPool(new ConnectionPool(config.getInt("minio.pool", 50), 2, TimeUnit.MINUTES))
                .connectTimeout(4, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build();

        minioClient = MinioClient.builder()
            .region(config.get("minio.region"))
            .endpoint(config.get("minio.server"))
            .credentials(config.get("minio.access.key"), config.get("minio.secret.key"))
            .httpClient(httpClient)
            .build();
    }

    protected void setupConfig() {
        Mapping mapping = new Mapping()
                .map("HTTP_SERVER_MIN_THREADS", "http.server.min.threads")
                .map("HTTP_SERVER_MIN_MAXTHREADS", "http.server.min.maxthreads")
                .map("HTTP_SERVER_MIN_MAXTHREADS_CPU_MULTIPLIER", "http.server.min.maxthreadscpumultiplier")

                .map("OAUTH2_INTERAAPPS_CLIENT_ID", "oauth2.interaapps.id")
                .map("OAUTH2_INTERAAPPS_CLIENT_SECRET", "oauth2.interaapps.secret")
                .map("OAUTH2_TWITCH_CLIENT_ID", "oauth2.twitch.id")
                .map("OAUTH2_TWITCH_CLIENT_SECRET", "oauth2.twitch.secret")
                .map("OAUTH2_GITHUB_CLIENT_ID", "oauth2.github.id")
                .map("OAUTH2_GITHUB_CLIENT_SECRET", "oauth2.github.secret")
                .map("OAUTH2_GOOGLE_CLIENT_ID", "oauth2.google.id")
                .map("OAUTH2_GOOGLE_CLIENT_SECRET", "oauth2.google.secret")
                .map("OAUTH2_DISCORD_CLIENT_ID", "oauth2.discord.id")
                .map("OAUTH2_DISCORD_CLIENT_SECRET", "oauth2.discord.secret")

                .map("OAUTH2_OIDC_CLIENT_ID", "oauth2.oidc.id")
                .map("OAUTH2_OIDC_CLIENT_SECRET", "oauth2.oidc.secret")
                .map("OAUTH2_OIDC_AUTH_ENDPOINT", "oauth2.oidc.authendpoint")
                .map("OAUTH2_OIDC_TOKEN_ENDPOINT", "oauth2.oidc.tokenendpoint")
                .map("OAUTH2_OIDC_USERINFO_ENDPOINT", "oauth2.oidc.userinfoendpoint")


                .map("PASTEFY_GRANT_ACCESS_REQUIRED", "pastefy.grantaccessrequired")
                .map("PASTEFY_LOGIN_REQUIRED", "pastefy.loginrequired")
                .map("PASTEFY_LOGIN_REQUIRED_CREATE", "pastefy.loginrequired.create")
                .map("PASTEFY_LOGIN_REQUIRED_READ", "pastefy.loginrequired.read")
                .map("PASTEFY_LIST_PASTES", "pastefy.listpastes")
                .map("PASTEFY_PUBLIC_STATS", "pastefy.publicstats")
                .map("PASTEFY_PUBLIC_PASTES", "pastefy.publicpastes")
                .map("PASTEFY_META_TAGS", "pastefy.metatags")
                .map("PASTEFY_META_TAGS_PREVIEW_LENGTH", "pastefy.metatags.previewlength")
                .map("PASTEFY_CUSTOM_BODY", "pastefy.custombody")
                .map("PASTEFY_CUSTOM_HEADER", "pastefy.customheader")
                .map("PASTEFY_PAGINATION_PAGE_LIMIT", "pastefy.paginaton.pagelimit")
                .map("PASTEFY_DEV", "pastefy.dev")

                .map("PASTEFY_AUTOMIGRATE", "pastefy.automigrate")

                .map("ELASTICSEARCH_URL", "elasticsearch.url")
                 .map("ELASTICSEARCH_USER", "elasticsearch.user")
                .map("ELASTICSEARCH_PASSWORD", "elasticsearch.password")
                .map("ELASTICSEARCH_API_KEY", "elasticsearch.apikey")

                .map("REDIS_HOST", "redis.host")
                .map("REDIS_PORT", "redis.port")
                .map("REDIS_POOL_MAX", "redis.pool.max")
                .map("REDIS_POOL_MAX_IDLE", "redis.pool.maxidle")
                .map("REDIS_POOL_MIN_IDLE", "redis.pool.minidle")
                .map("REDIS_POOL_TEXT_ON_BORROW", "redis.pool.textonborrow")
                .map("REDIS_POOL_TEST_WHILE_IDLE", "redis.pool.testwhileitdle")
                .map("REDIS_POOL_TIME_BETWEEN_EVICTION_MILLIS", "redis.pool.timebetweenevictionrunsmillis")
                .map("REDIS_POOL_MIN_EVICTABLE_IDLE_TIME_MILLIS", "redis.pool.minevictableIdletimemillis")
                .map("REDIS_POOL_TIMEOUT", "redis.pool.timeout")

                .map("MINIO_SERVER", "minio.server")
                .map("MINIO_BUCKET", "minio.bucket")
                .map("MINIO_ACCESS_KEY", "minio.access.key")
                .map("MINIO_SECRET_KEY", "minio.secret.key")
                .map("MINIO_POOL", "minio.pool")

                .map("MINIO_PASTESIZE_THRESHOLD", "minio.pastesize.threshold")

                .map("AI_ANTHROPIC_TOKEN", "ai.antrophic.token")
                .map("AI_GOOGLE_TOKEN", "ai.google.token")
                .map("AI_PROVIDER", "ai.provider")
                .map("AI_MODEL", "ai.model")
                .map("AI_ENGAGEMENT_THRESHOLD", "ai.engagement.threshold")
                .map("AI_JOB_WORKERS", "ai.jobs.workers")
                .map("AI_JOB_POLL_INTERVAL_MILLIS", "ai.jobs.pollintervalmillis")
                .map("AI_JOB_SWEEPER_ENABLED", "ai.jobs.sweeperenabled")
                .map("AI_JOB_SWEEP_INTERVAL_MILLIS", "ai.jobs.sweepintervalmillis")
                .map("AI_JOB_LEASE_SECONDS", "ai.jobs.leaseseconds")
                .map("AI_JOB_MAX_ATTEMPTS", "ai.jobs.maxattempts")
                .map("AI_JOB_RETRY_DELAY_SECONDS", "ai.jobs.retrydelayseconds")

                .map("ANALYTICS_CLICKHOUSE_URL", "analytics.clickhouse.url")
                .map("ANALYTICS_CLICKHOUSE_DATABASE", "analytics.clickhouse.database")
                .map("ANALYTICS_CLICKHOUSE_TABLE", "analytics.clickhouse.table")
                .map("ANALYTICS_CLICKHOUSE_USER", "analytics.clickhouse.user")
                .map("ANALYTICS_CLICKHOUSE_PASSWORD", "analytics.clickhouse.password")
                .map("ANALYTICS_CLICKHOUSE_AUTOMIGRATE", "analytics.clickhouse.automigrate")
                .map("ANALYTICS_RETENTION_DAYS", "analytics.retentiondays")
                .map("ANALYTICS_BATCH_SIZE", "analytics.batchsize")
                .map("ANALYTICS_FLUSH_INTERVAL_MILLIS", "analytics.flushintervalmillis")
                .map("ANALYTICS_QUEUE_CAPACITY", "analytics.queuecapacity")
                .map("ANALYTICS_HTTP_CONNECT_TIMEOUT_MILLIS", "analytics.http.connecttimeoutmillis")
                .map("ANALYTICS_HTTP_REQUEST_TIMEOUT_MILLIS", "analytics.http.requesttimeoutmillis")
                .map("ANALYTICS_IP_HASH_SALT", "analytics.iphashsalt")
                .map("ANALYTICS_IP_SOURCE", "analytics.ipsource")
                .map("ANALYTICS_IP_HEADER", "analytics.ipheader")
                .map("ANALYTICS_GEOIP_MMDB_PATH", "analytics.geoip.mmdbpath")
                .map("ANALYTICS_TRACK_BOTS", "analytics.trackbots")

                .map("DATABASE_CUSTOMPARAMS_CACHE_PREP_STMTS", "database.customparams.cachePrepStmts")
                .map("DATABASE_CUSTOMPARAMS_PREP_STMT_CACHE_SIZE", "database.customparams.prepStmtCacheSize")
                .map("DATABASE_CUSTOMPARAMS_PREP_STMT_CACHE_SQL_LIMIT", "database.customparams.prepStmtCacheSqlLimit")
                .map("DATABASE_CUSTOMPARAMS_USE_SERVER_PREP_STMTS", "database.customparams.useServerPrepStmts")
                .map("DATABASE_CUSTOMPARAMS_CACHE_RESULT_SET_METADATA", "database.customparams.cacheResultSetMetadata")
                .map("DATABASE_CUSTOMPARAMS_CACHE_SERVER_CONFIGURATION", "database.customparams.cacheServerConfiguration")
                .map("DATABASE_CUSTOMPARAMS_MAINTAIN_TIME_STATS", "database.customparams.maintainTimeStats");

        getBackendPlugins().forEach(p -> p.customConfigMapping(mapping));

        config.add(new EnvFile(new File(".env")).withVariables(), new MappingTryout(mapping, Config::basicEnvMapping));

        loginRequired = config.get("pastefy.loginrequired", "false").toLowerCase(Locale.ROOT).equals("true");
        loginRequiredForCreate = loginRequired || config.get("pastefy.loginrequired.create", "false").toLowerCase(Locale.ROOT).equals("true");
        loginRequiredForRead = loginRequired || config.get("pastefy.loginrequired.read", "false").toLowerCase(Locale.ROOT).equals("true");
        publicPastesEnabled = config.get("pastefy.publicpastes", "true").toLowerCase(Locale.ROOT).equals("true");
    }

    protected void initPlugins() {
        // Go through plugins folder and register everything
        File pluginsFolder = new File("plugins");
        if (!pluginsFolder.exists() || !pluginsFolder.isDirectory())
            return;

        File[] pluginEntries = pluginsFolder.listFiles();
        if (pluginEntries == null)
            return;

        for (File file : pluginEntries) {
            File pluginFolder = new File(file.getPath());
            if (!pluginFolder.isDirectory())
                continue;

            try {
                PastefyPlugin pastefyPlugin = new PastefyPlugin(pluginFolder.getPath());
                System.out.println("Registered plugin " + pastefyPlugin.config.name);
                plugins.put(pastefyPlugin.config.name, pastefyPlugin);
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
    }

    protected void setupModels() {
        try {
            Supplier<SQL> factory;
            String driverName = config.get("database.driver", "none");
            switch (driverName) {
                case "mysql": {
                    factory = () -> {
                        MySQL sql = new MySQL(
                                config.get("database.host", "localhost"),
                                config.getInt("database.port", 3306),
                                config.get("database.name", "app"),
                                config.get("database.user", "root"),
                                config.get("database.password", "")
                        );

                        if (config.getObject("database.customparams") != null) {
                            config.getObject("database.customparams").forEach((key, value) -> {
                                sql.setCustomParam(key, value.string());
                            });
                        }
                        return sql;
                    };


                    break;
                }
                case "sqlite": {
                    factory = () -> new SQLite(config.get("database.file", "sb.sqlite"));
                    break;
                }
                default: {
                    throw new ORMConfigurationException("Unknown database driver " + driverName);
                }
            }


            SQLPool sqlPool = new SQLPool(new MinMaxScaler(config.getInt("database.pool.min", 20), config.getInt("database.pool.max", 50)), factory);


            /*if (this.isDevMode()) sqlPool.addQueryLogger((query, parameters) -> {
                System.out.println(query + " | " + Arrays.toString(parameters));
            });*/

            Handler handler = new ConsoleHandler();
            handler.setLevel(Level.ALL);
            // Logger.getLogger("ORM").addHandler(handler);
            // Logger.getLogger("ORM").setLevel(Level.ALL);
            ORMConfig ormConfig = new ORMConfig()
                    .setTablePrefix("pastefy_")
                    .addTypeMapper(new AbstractDataTypeMapper());

            ORM.register(Paste.class.getPackage(), sqlPool, ormConfig);

            if (config.get("pastefy.automigrate", "true").equals("true")) {
                ORM.autoMigrate();
            }

        } catch (ORMConfigurationException e) {
            throw new IllegalStateException("Failed to configure database models", e);
        }

        getBackendPlugins().forEach(PastefyBackendPlugin::setupModels);
    }

    protected void setupElastic() {
        if (config.has("elasticsearch.url")) {
            String host = config.get("elasticsearch.url");

            elasticsearchClient = ElasticsearchClient.of(b -> {
                b = b.host(host);
                if (config.has("elasticsearch.user") && config.has("elasticsearch.password")) {
                    System.out.println("ELASTIC: Using username and password for authentication");
                    b = b.usernameAndPassword(config.get("elasticsearch.user", "elastic"), config.get("elasticsearch.password", "changeme"));
                } else {
                    System.out.println("ELASTIC: Using API key for authentication");
                    b = b.apiKey(config.get("elasticsearch.apikey", "elastic"));
                }
                return b;
            });

            for (String index : INDEXES) {
                try {
                    if (elasticsearchClient.indices().exists(e -> e.index(index)).value()) {
                        availableIndexes.add(index);
                    }
                } catch (IOException e) {
                    System.out.println("ELASTIC: Index " + index + " does not exist");
                }
            }

            if (config.get("pastefy.automigrate", "true").equals("true")) {
                ElasticMigrator elasticMigrator = new ElasticMigrator(this, elasticsearchClient);
                try {
                    elasticMigrator.migrateAll();
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }
        }
    }

    protected void setupPassport() {
        passport = new Passport("/api/v2/auth");
        oAuth2Strategy = new OAuth2Strategy(getConfig().get("server.name", "http://localhost"));
        oAuth2Strategy.setHttpCallbackHandler(new OAuth2Callback());

        if (!getConfig().get("oauth2.interaapps.id", "NONE").equalsIgnoreCase("NONE"))
            oAuth2Strategy.use("interaapps", new InteraAppsOAuth2Provider(getConfig().get("oauth2.interaapps.id"), getConfig().get("oauth2.interaapps.secret")).setScopes("user:read", "contacts.accepted:read"));
        if (!getConfig().get("oauth2.google.id", "NONE").equalsIgnoreCase("NONE"))
            oAuth2Strategy.use("google", new GoogleOAuth2Provider(getConfig().get("oauth2.google.id"), getConfig().get("oauth2.google.secret")));
        if (!getConfig().get("oauth2.discord.id", "NONE").equalsIgnoreCase("NONE"))
            oAuth2Strategy.use("discord", new DiscordOAuth2Provider(getConfig().get("oauth2.discord.id"), getConfig().get("oauth2.discord.secret")));
        if (!getConfig().get("oauth2.github.id", "NONE").equalsIgnoreCase("NONE"))
            oAuth2Strategy.use("github", new GitHubOAuth2Provider(getConfig().get("oauth2.github.id"), getConfig().get("oauth2.github.secret")));
        if (!getConfig().get("oauth2.twitch.id", "NONE").equalsIgnoreCase("NONE"))
            oAuth2Strategy.use("twitch", new TwitchOAuth2Provider(getConfig().get("oauth2.twitch.id"), getConfig().get("oauth2.twitch.secret")));
        if (!getConfig().get("oauth2.oidc.id", "NONE").equalsIgnoreCase("NONE")) {
            oAuth2Strategy.use("oidc", new CustomOAuth2Provider(
                    getConfig().get("oauth2.oidc.id"),
                    getConfig().get("oauth2.oidc.secret"),
                    getConfig().get("oauth2.oidc.authendpoint"),
                    getConfig().get("oauth2.oidc.tokenendpoint"),
                    getConfig().get("oauth2.oidc.userinfoendpoint")
            ));
        }

        getBackendPlugins().forEach(PastefyBackendPlugin::setupPassport);
        passport.use("oauth2", oAuth2Strategy);
    }

    public void setupServer() {
        httpRouter.port(config.getInt("http.server.port", 80));

        if (config.has("http.server.cors")) {
            httpRouter.beforeInterceptor(new CORSPolicy(config.get("http.server.cors")));
        }

        httpRouter.beforeInterceptor(new MultipartPolicy(config.get("http.server.tmp", null)));
        httpRouter.responseTransformer(new SerializedResponseTransformer().ignoreStrings());

        oAuth2Strategy.getProviders().forEach((name, authService) -> {
            System.out.println("ADDED " + name + " as auth provider");
        });

        httpRouter.exceptionHandler((exchange, throwable) -> {
            if (throwable instanceof RuntimeException) {
                if (throwable.getCause() != null)
                    throwable = throwable.getCause();
            }

            exchange.status(500);

            if (throwable instanceof HTTPException) {
                HTTPException httpException = (HTTPException) throwable;
                exchange.status(httpException.status);
            }

            return new ExceptionResponse(throwable);
        });
        httpRouter.middleware("auth", new AuthMiddleware());
        httpRouter.middleware("admin", new AdminMiddleware());


        httpRouter.middleware("blocked-check", new BlockedMiddleware());
        httpRouter.middleware("awaiting-access-check", new AwaitingAccessMiddleware());

        httpRouter.middleware("auth-login-required-read", exchange -> {
            if (loginRequiredForRead && (exchange.attrib("user") == null || !((User) exchange.attrib("user")).roleCheck()))
                throw new AuthenticationException();
            return null;
        });
        httpRouter.middleware("auth-login-required-create", exchange -> {
            if (loginRequiredForCreate && (exchange.attrib("user") == null || !((User) exchange.attrib("user")).roleCheck()))
                throw new AuthenticationException();
            return null;
        });

        httpRouter.middleware("public-pastes-endpoint", exchange -> {
            if (!publicPastesEnabled)
                throw new FeatureDisabledException();
            return null;
        });

        if (getConfig().has("ratelimiter.millis"))
            httpRouter.middleware("rate-limiter", new RateLimitMiddleware(getConfig().getInt("ratelimiter.millis", 5000), getConfig().getInt("ratelimiter.limit", 5)).createAutoDeadRateLimitsRemover(1000 * 60 * 10));
        else
            httpRouter.middleware("rate-limiter", e -> null);

        httpRouter.middleware("image-rate-limiter", new RateLimitMiddleware(5000, 3).createAutoDeadRateLimitsRemover(1000 * 60 * 10));

        httpRouter.beforeInterceptor(exchange -> {
            exchange.header("Server", "InteraApps-Pastefy");

            exchange.attrib("loggedIn", false);
            exchange.attrib("user", null);
            String accessToken = null;
            if (exchange.header("x-auth-key") != null)
                accessToken = exchange.header("x-auth-key");

            if (exchange.bearerAuth() != null) {
                accessToken = exchange.bearerAuth();
            } else if (exchange.header("Authorization") != null) {
                if (exchange.header("Authorization").startsWith("Basic ")) {
                    String authorization = new String(Base64.getDecoder().decode(exchange.header("Authorization").substring(6)));
                    String[] parts = authorization.split(":");
                    if (parts.length == 2) {
                        accessToken = parts[1];
                    }
                }
            }

            if (accessToken != null) {
                AuthKey authKey = Repo.get(AuthKey.class).where("key", accessToken).first();
                if (!oAuth2Strategy.getProviders().isEmpty() && authKey != null) {
                    User user = Repo.get(User.class).get(authKey.userId);

                    if (user != null) {
                        exchange.attrib("loggedIn", true);
                        exchange.attrib("user", user);
                        exchange.attrib("authkey", authKey);
                    }
                }
            }

            return false;
        });

        List<PastefyPlugin> list = plugins.values().stream().filter(p -> p.config.frontend != null).collect(Collectors.toList());
        list.forEach(p -> {
            if (p.config.frontend.folder != null && p.config.frontend.entrypoint != null) {
                System.out.println("Registered plugin " + p.config.name + " frontend directory");
                System.out.println("- Public: " + p.getPublicFolder());
                System.out.println("- Path: " + p.path + "/" + p.config.frontend.folder);
                httpRouter.staticDirectory(p.getPublicFolder(), p.path + "/" + p.config.frontend.folder);
            }
        });


        try {
            homeHTML = FileUtils.readFile(getClass().getClassLoader().getResourceAsStream("static/index.html"));

            StringBuilder registerPlugins = new StringBuilder();
            list.forEach(p -> {
                if (p.config.frontend != null && p.config.frontend.folder != null && p.config.frontend.entrypoint != null) {
                    registerPlugins
                            .append("{")
                            .append("\"config\": ")
                            .append(new Gson().toJson(p.config))
                            .append(", \"entrypoint\": \"")
                            .append(p.getPublicFolder())
                            .append("/")
                            .append(p.config.frontend.entrypoint)
                            .append('"')
                            .append("},\n");
                }
            });

            String customHeaders = config.get("pastefy.customheader", "");
            String customBody = config.get("pastefy.custombody", "");

            homeHTML = homeHTML
                    .replace("/*PASTEFY_PLUGINS*/", registerPlugins.toString())
                    .replace("<!--CUSTOM_HEADERS-->", customHeaders)
                    .replace("<!--CUSTOM_BODY-->", customBody);
        } catch (RuntimeException e) {
            e.printStackTrace();
        }

        RequestHandler requestHandler = exchange -> {
            if (homeHTML == null) {
                throw new NotFoundException();
            }

            exchange.header("Content-Type", "text/html; charset=UTF-8");
            exchange.write(homeHTML);
            return "";
        };

        httpRouter.controller(HttpController.class, AppController.class.getPackage());

        passport.createRoutes(httpRouter);

        getBackendPlugins().forEach(PastefyBackendPlugin::beforeRoutes);

        httpRouter.get("/assets/{*:path}", e -> {
            e.header("Cache-Control", "public, max-age=604800, immutable");
            return null;
        });

        httpRouter.get("/", requestHandler);
        httpRouter.staticResourceDirectory("/", "static");
        httpRouter.get("/assets/{*:path}", e -> {
            throw new NotFoundException();
        });

        httpRouter.get("/api/{*:path}", e -> {
            throw new NotFoundException();
        });

        httpRouter.get("/{*:path}", requestHandler);

        Timer timer = new Timer();

        timer.schedule(new TimerTask() {
            public void run() {
                // Delete expired pastes
                Repo.get(Paste.class)
                        .where("expireAt", "<", Timestamp.from(Instant.now()))
                        .whereNotNull("expireAt")
                        .all()
                        .forEach(Paste::delete);
            }
        }, 0, 1000 * 60);
        if (aiEnabled()) {
            backgroundJobService.start();
            pasteAIInfoService.start();
        }
        getBackendPlugins().forEach(PastefyBackendPlugin::setupServer);
    }

    public void start() {
        httpRouter.start();
        httpRouter.join();
    }

    public static void main(String[] args) {
        instance = new Pastefy();
        int exitCode = new CommandLine(new PastefyCLI()).execute(args);
        System.exit(exitCode);
    }

    public Passport getPassport() {
        return passport;
    }

    public OAuth2Strategy getOAuth2Strategy() {
        return oAuth2Strategy;
    }

    public Config getConfig() {
        return config;
    }

    public boolean isLoginRequired() {
        return loginRequired;
    }

    public boolean isLoginRequiredForCreate() {
        return loginRequiredForCreate;
    }

    public boolean isLoginRequiredForRead() {
        return loginRequiredForRead;
    }


    public boolean publicPastesEnabled() {
        return publicPastesEnabled;
    }

    public PasteAI getPasteAI() {
        return pasteAI;
    }
    public boolean aiEnabled() {
        return pasteAI != null;
    }

    public PasteAIInfoService getPasteAIInfoService() {
        return pasteAIInfoService;
    }

    public String getHomeHTML() {
        return homeHTML;
    }

    public List<PastefyBackendPlugin> getBackendPlugins() {
        return plugins.values().stream()
                .filter(p -> p.backendPlugin != null)
                .map(p -> p.backendPlugin)
                .collect(Collectors.toList());
    }

    public ElasticsearchClient getElasticsearchClient() {
        return elasticsearchClient;
    }

    public boolean isElasticsearchEnabled() {
        return elasticsearchClient != null;
    }

    public MinioClient getMinioClient() {
        return minioClient;
    }

    public boolean isMinioEnabled() {
        return minioClient != null;
    }

    public String getMinioBucket() {
        return config.get("minio.bucket");
    }

    public boolean isIndexAvailable(String index) {
        return availableIndexes.contains(index);
    }

    public boolean isDevMode() {
        return config.get("pastefy.dev", "false").toLowerCase(Locale.ROOT).equals("true");
    }

    public Jedis getRedisClient() {
        return redisPool.getResource();
    }
    public boolean isRedisEnabled() {
        return redisPool != null;
    }

    public AnalyticsService getAnalyticsService() {
        return analyticsService;
    }

    public boolean analyticsEnabled() {
        return analyticsService != null;
    }

    public ExecutorService getExecutor() {
        return executor;
    }

    public void executeAsync(Runnable task) {
        executor.submit(task);
    }
}
