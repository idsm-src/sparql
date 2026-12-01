package cz.iocb.sparql.endpoint;

import static cz.iocb.sparql.endpoint.EndpointServlet.OutputType.RDF_JSON;
import static cz.iocb.sparql.engine.imcode.SqlConstruct.ConstructColumn.PREDICATE;
import static cz.iocb.sparql.engine.imcode.SqlConstruct.ConstructColumn.SUBJECT;
import static java.nio.charset.StandardCharsets.UTF_8;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import javax.naming.Context;
import javax.naming.InitialContext;
import javax.naming.NamingException;
import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import cz.iocb.sparql.engine.config.SparqlDatabaseConfiguration;
import cz.iocb.sparql.engine.error.TranslateExceptions;
import cz.iocb.sparql.engine.error.TranslateMessage;
import cz.iocb.sparql.engine.model.DataSet;
import cz.iocb.sparql.engine.model.IriNode;
import cz.iocb.sparql.engine.rdf.BlankNode;
import cz.iocb.sparql.engine.rdf.DirLangStringLiteral;
import cz.iocb.sparql.engine.rdf.Iri;
import cz.iocb.sparql.engine.rdf.LangStringLiteral;
import cz.iocb.sparql.engine.rdf.Literal;
import cz.iocb.sparql.engine.rdf.RdfTerm;
import cz.iocb.sparql.engine.rdf.TripleTerm;
import cz.iocb.sparql.engine.rdf.TypedLiteral;
import cz.iocb.sparql.engine.rdf.Variable;
import cz.iocb.sparql.engine.request.Engine;
import cz.iocb.sparql.engine.request.LimitExceedException;
import cz.iocb.sparql.engine.request.Request;
import cz.iocb.sparql.engine.request.Request.PreparedQuery;
import cz.iocb.sparql.engine.request.Result;
import cz.iocb.sparql.engine.request.Result.ResultType;
import cz.iocb.sparql.engine.translator.ServiceException;



/**
 * SPARQL 1.2 protocol endpoint. Queries arrive by GET or by POST (URL-encoded form or {@code application/sparql-query})
 * with the optional {@code version} parameter (a parameter of the media type for the direct POST), and the result is
 * serialised in the format chosen from the {@code format} parameter or the Accept header. When the request announces
 * SPARQL 1.2 (by the parameter, by the VERSION declaration or by the {@code version} parameter of an accepted media
 * type), the result announces RDF 1.2 too: by the {@code version} member of the JSON head, by the VERSION directive of
 * Turtle, TriG, N-Triples and N-Quads, and by the {@code version} parameter of their media types. A GET without a query
 * serves the page with the SPARQL editor to browsers and the service description otherwise; {@code ?info} returns a
 * JSON summary of prefixes, properties and classes. The initial parameters of the servlet are {@code resource}, the
 * JNDI name of the configuration, and the settings of the servlet named as {@link ServletSettings} names them, like
 * {@code fetch-size}, {@code timeout} or {@code max-timeout} (see {@link #getSettings}). The outcome of a query is kept
 * in attributes of the request ({@link #QUERY_ATTRIBUTE}, {@link #ERROR_ATTRIBUTE} and {@link #STATUS_ATTRIBUTE}), so
 * that a filter or the access log of the container can log it.
 */
public class EndpointServlet extends HttpServlet
{
    /**
     * Serialization version.
     */
    private static final long serialVersionUID = 1L;

    /**
     * The SPARQL editor of the page, the web component of Ontotext (ontotext-yasgui-web-component), on a CDN.
     */
    private static final String EDITOR_SCRIPT = "https://cdn.jsdelivr.net/npm/ontotext-yasgui-web-component@1.8.5"
            + "/dist/ontotext-yasgui-web-component/ontotext-yasgui-web-component.esm.js";

    /**
     * The icon font that the SPARQL editor uses, on a CDN.
     */
    private static final String EDITOR_ICONS = "https://cdn.jsdelivr.net/npm/remixicon@4.9.1/fonts/remixicon.css";


    /**
     * Supported result serialisations with their MIME type and the result forms they apply to.
     */
    static enum OutputType
    {
        /**
         * No acceptable serialisation.
         */
        NONE(""),

        /**
         * SPARQL Query Results XML Format.
         */
        SPARQL_XML("application/sparql-results+xml", ResultType.SELECT, ResultType.ASK),

        /**
         * SPARQL Query Results JSON Format.
         */
        SPARQL_JSON("application/sparql-results+json", ResultType.SELECT, ResultType.ASK),

        /**
         * RDF/XML.
         */
        RDF_XML("application/rdf+xml", ResultType.DESCRIBE, ResultType.CONSTRUCT),

        /**
         * RDF/JSON.
         */
        RDF_JSON("application/rdf+json", ResultType.DESCRIBE, ResultType.CONSTRUCT),

        /**
         * N-Triples.
         */
        NTRIPLES("application/n-triples", ResultType.DESCRIBE, ResultType.CONSTRUCT),

        /**
         * N-Quads (all triples in the default graph).
         */
        NQUADS("application/n-quads", ResultType.DESCRIBE, ResultType.CONSTRUCT),

        /**
         * TriG (all triples in the default graph).
         */
        TRIG("application/trig", ResultType.DESCRIBE, ResultType.CONSTRUCT),

        /**
         * Turtle.
         */
        TURTLE("text/turtle", ResultType.DESCRIBE, ResultType.CONSTRUCT),

        /**
         * Tab-separated values.
         */
        TSV("text/tab-separated-values", ResultType.SELECT, ResultType.ASK, ResultType.DESCRIBE, ResultType.CONSTRUCT),

        /**
         * Comma-separated values.
         */
        CSV("text/csv", ResultType.SELECT, ResultType.ASK, ResultType.DESCRIBE, ResultType.CONSTRUCT);

        /**
         * MIME type.
         */
        private final String mime;

        /**
         * Result forms the serialisation applies to.
         */
        private final ResultType[] variants;

        /**
         * Creates the output type.
         *
         * @param mime the MIME type
         * @param variants result forms the serialisation applies to
         */
        private OutputType(String mime, ResultType... variants)
        {
            this.mime = mime;
            this.variants = variants;
        }


        /**
         * Output type of the MIME type applicable to the result form (any form when null); {@link #NONE} if there is
         * none.
         *
         * @param mime the MIME type
         * @param variant the sign variant
         * @return output type of the MIME type applicable to the result form (any form when null); {@link #NONE} if
         *         there is none
         */
        public static OutputType getOutputType(String mime, ResultType variant)
        {
            for(OutputType value : OutputType.values())
            {
                if(value.mime.equals(mime))
                    for(ResultType v : value.variants)
                        if(v == variant || variant == null)
                            return value;
            }

            return NONE;
        }


        /**
         * MIME type of the serialisation.
         *
         * @return MIME type of the serialisation
         */
        public String getMime()
        {
            return mime;
        }


        /**
         * True if the media type has the optional {@code version} parameter announcing RDF 1.2 features.
         *
         * @return true if the media type has the optional {@code version} parameter, false otherwise
         */
        public boolean hasVersionParameter()
        {
            return this == SPARQL_JSON || this == TURTLE || this == TRIG || this == NTRIPLES || this == NQUADS;
        }
    }


    /**
     * Triples grouped by subject and predicate, in insertion order, for graph serialisations.
     */
    static class Graph extends LinkedHashMap<RdfTerm, LinkedHashMap<RdfTerm, LinkedHashSet<RdfTerm>>>
    {
        /**
         * Serialization version.
         */
        private static final long serialVersionUID = 1L;


        /**
         * Creates an empty graph.
         */
        Graph()
        {
        }

    }


    /**
     * The client has closed the connection before the response has been written.
     */
    static final class ClientAbortedException extends IOException
    {
        /**
         * Serialization version.
         */
        private static final long serialVersionUID = 1L;


        /**
         * Creates the exception.
         *
         * @param cause the error that the cancelled request has ended by, or null
         */
        ClientAbortedException(Throwable cause)
        {
            super("the client has closed the connection", cause);
        }
    }


    /**
     * Check, while a result is written, that the client still takes the response, which needs no internal API of the
     * container: the writer of the response does not report the failures of writing to a client that has closed the
     * connection, it keeps them for {@link PrintWriter#checkError}, which flushes the writer, so every so many rows
     * (see {@link ServletSettings#clientCheckRows()}), or once so much time has passed since the last check (see
     * {@link ServletSettings#clientCheckInterval()}), the writer is flushed and its error checked, unless the response
     * is not committed yet: nothing has been sent then, so nothing can have failed, and the flush would commit the
     * response, whose status could tell an error no more. So the writing of the result ends soon after the client has
     * closed the connection also where the watch of the connection does nothing (see {@link ClientWatch}), like for a
     * stream of HTTP/2, which the client resets when it gives the request up, and behind a proxy that closes its
     * connection once it has failed to write the response to its client.
     */
    static final class ClientCheck
    {
        /**
         * The response.
         */
        private final HttpServletResponse response;

        /**
         * The writer of the response.
         */
        private final PrintWriter out;

        /**
         * Largest number of rows between two checks.
         */
        private final int checkRows;

        /**
         * Longest time between two checks in nanoseconds.
         */
        private final long checkInterval;

        /**
         * Rows since the last check.
         */
        private int rows = 0;

        /**
         * Time of the last check in {@link System#nanoTime} units.
         */
        private long checked = System.nanoTime();


        /**
         * Creates the check of the response.
         *
         * @param response the response
         * @param out the writer of the response
         * @param settings the settings of the servlet, which tell how often the client is checked
         */
        ClientCheck(HttpServletResponse response, PrintWriter out, ServletSettings settings)
        {
            this.response = response;
            this.out = out;
            this.checkRows = settings.clientCheckRows();
            this.checkInterval = settings.clientCheckInterval().toNanos();
        }


        /**
         * Moves the result to its next row, having checked first, when it is time, that the client still takes the
         * response.
         *
         * @param result the result
         * @return true if the result has moved to its next row, false at its end
         * @throws ClientAbortedException if the client has closed the connection
         * @throws SQLException on database errors
         */
        boolean next(Result result) throws ClientAbortedException, SQLException
        {
            if(++rows >= checkRows || System.nanoTime() - checked >= checkInterval)
            {
                rows = 0;
                checked = System.nanoTime();

                if(response.isCommitted() && out.checkError())
                    throw new ClientAbortedException(null);
            }

            return result.next();
        }
    }


    /**
     * Status logged for a request whose client has closed the connection before the response has been written, as nginx
     * logs it.
     */
    public static final int CLIENT_CLOSED_REQUEST = 499;

    /**
     * Name of the request attribute holding the text of the query the request evaluates (the query of the service
     * description for a GET without a query).
     */
    public static final String QUERY_ATTRIBUTE = "cz.iocb.sparql.endpoint.query";

    /**
     * Name of the request attribute holding the exception the evaluation of the query has ended by, unless the client
     * has closed the connection.
     */
    public static final String ERROR_ATTRIBUTE = "cz.iocb.sparql.endpoint.error";

    /**
     * Name of the request attribute holding the status the request is logged with (an {@link Integer}): the status of
     * the response, but {@link #CLIENT_CLOSED_REQUEST} for a client that has closed the connection, and the status of
     * the error for a query that has failed after the response was committed, which the response cannot take any more.
     */
    public static final String STATUS_ATTRIBUTE = "cz.iocb.sparql.endpoint.status";

    /**
     * Logger of request processing.
     */
    private static final Logger logger = LoggerFactory.getLogger(EndpointServlet.class);

    /**
     * Engine creating the requests.
     */
    private Engine engine;

    /**
     * Configuration of the endpoint.
     */
    private SparqlDatabaseConfiguration sparqlConfig;

    /**
     * The JSON summary that the {@code info} request serves, made on its first use.
     */
    private String info = null;

    /**
     * Settings of the servlet, given by its initial parameters.
     */
    private ServletSettings settings = ServletSettings.DEFAULT;


    /**
     * Creates the servlet; the configuration is read in {@link #init}.
     */
    public EndpointServlet()
    {
    }


    /**
     * Creates the servlet over the engine with the default settings, without {@link #init} (for tests).
     *
     * @param engine the engine
     */
    EndpointServlet(Engine engine)
    {
        this(engine, ServletSettings.DEFAULT);
    }


    /**
     * Creates the servlet over the engine with the given settings, without {@link #init} (for tests).
     *
     * @param engine the engine
     * @param settings the settings of the servlet
     */
    EndpointServlet(Engine engine, ServletSettings settings)
    {
        this.engine = engine;
        this.sparqlConfig = engine.getConfig();
        this.settings = settings;
    }


    @Override
    public void init(ServletConfig config) throws ServletException
    {
        try
        {
            String resourceName = config.getInitParameter("resource");

            if(resourceName == null || resourceName.isEmpty())
                throw new IllegalArgumentException("resource name is not set");

            settings = getSettings(config);

            Context context = (Context) (new InitialContext()).lookup("java:comp/env");
            sparqlConfig = (SparqlDatabaseConfiguration) context.lookup(resourceName);
            engine = new Engine(sparqlConfig);
        }
        catch(NamingException | IllegalArgumentException e)
        {
            throw new ServletException(e);
        }
    }


    /**
     * The settings of the servlet that its initial parameters give: a parameter named by a setting sets that setting
     * (see {@link ServletSettings#with(String, String)}), the others keep their defaults. A parameter that is neither a
     * setting nor {@code resource} sets nothing, which is logged as a warning, as its name is likely misspelt.
     *
     * @param config the configuration of the servlet
     * @return the settings of the servlet
     * @throws IllegalArgumentException if a parameter gives no value of its setting
     */
    static ServletSettings getSettings(ServletConfig config)
    {
        ServletSettings settings = ServletSettings.DEFAULT;

        for(String name : Collections.list(config.getInitParameterNames()))
        {
            if(ServletSettings.NAMES.contains(name))
                settings = settings.with(name, config.getInitParameter(name));
            else if(!name.equals("resource"))
                logger.warn("the initial parameter {} of the servlet {} is no setting and sets nothing", name,
                        config.getServletName());
        }

        return settings;
    }


    @Override
    protected void doOptions(HttpServletRequest req, HttpServletResponse res) throws IOException, ServletException
    {
        setBasicHttpHeaders(req, res);
        super.doOptions(req, res);
    }


    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException
    {
        setBasicHttpHeaders(req, res);

        if(isHtmlRequest(req))
        {
            processHtmlRequest(res);
        }
        else if(isInfoRequest(req))
        {
            processInfoRequest(res);
        }
        else
        {
            String query = req.getParameter("query");
            String[] defaultGraphs = req.getParameterValues("default-graph-uri");
            String[] namedGraphs = req.getParameterValues("named-graph-uri");
            String[] versions = req.getParameterValues("version");

            if(query == null)
            {
                query = sparqlConfig.getServiceDescriptionQuery();
                defaultGraphs = null;
                namedGraphs = null;
                versions = null;
            }

            process(req, res, query, defaultGraphs, namedGraphs, versions, getTimeout(req));
        }
    }


    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse res) throws IOException
    {
        if(req.getCharacterEncoding() == null)
            req.setCharacterEncoding("UTF-8");

        setBasicHttpHeaders(req, res);

        String query = null;
        String[] defaultGraphs = req.getParameterValues("default-graph-uri");
        String[] namedGraphs = req.getParameterValues("named-graph-uri");
        String[] versions = req.getParameterValues("version");

        if(req.getContentType() != null && req.getContentType().matches("application/x-www-form-urlencoded.*"))
        {
            query = req.getParameter("query");
        }
        else if(req.getContentType() != null && req.getContentType().matches("application/sparql-query.*"))
        {
            query = new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

            // the direct POST gives the version as a parameter of the media type
            String version = getMediaTypeParameter(req.getContentType(), "version");

            if(version != null)
                versions = new String[] { version };
        }


        process(req, res, query, defaultGraphs, namedGraphs, versions, getTimeout(req));
    }


    /**
     * Sets the encoding and CORS headers, and the attachment file name requested by the {@code filename} parameter.
     *
     * @param req the HTTP request
     * @param res the HTTP response
     */
    private static void setBasicHttpHeaders(HttpServletRequest req, HttpServletResponse res)
    {
        res.setCharacterEncoding("UTF-8");

        res.setHeader("Access-Control-Allow-Headers",
                "x-requested-with, Content-Type, origin, authorization, accept, client-security-token");
        res.setHeader("Access-Control-Allow-Origin", "*");

        String filename = req.getParameter("filename");

        if(filename != null)
            res.setHeader("Content-Disposition", "attachment; filename=\"" + filename + "\"");
    }


    /**
     * Value of a parameter of a media type (for example {@code version} of
     * {@code application/sparql-query;version=1.2}), without the quotes of a quoted value; null when the parameter is
     * absent.
     *
     * @param mediaType the media type with its parameters
     * @param name the parameter name
     * @return value of the parameter, or null when it is absent
     */
    private static String getMediaTypeParameter(String mediaType, String name)
    {
        String[] parts = mediaType.split("[\t ]*;[\t ]*");

        for(int i = 1; i < parts.length; i++)
        {
            int separator = parts[i].indexOf('=');

            if(separator > 0 && parts[i].substring(0, separator).trim().equalsIgnoreCase(name))
            {
                String value = parts[i].substring(separator + 1).trim();

                if(value.length() > 1 && value.startsWith("\"") && value.endsWith("\""))
                    value = value.substring(1, value.length() - 1);

                return value;
            }
        }

        return null;
    }


    /**
     * True if the label announces SPARQL 1.2 ({@code 1.2} or {@code 1.2-basic}).
     *
     * @param version the version label, or null
     * @return true if the label announces SPARQL 1.2, false otherwise
     */
    private static boolean isVersion12(String version)
    {
        return "1.2".equals(version) || "1.2-basic".equals(version);
    }


    /**
     * True if the Accept header lists the media type of the format (or any media type) with the parameter
     * {@code version=1.2}.
     *
     * @param req the HTTP request
     * @param format the output type
     * @return true if the Accept header lists the media type of the format with the parameter {@code version=1.2}
     */
    private static boolean acceptsVersion12(HttpServletRequest req, OutputType format)
    {
        String accept = req.getHeader("accept");

        if(accept == null)
            return false;

        for(String value : accept.split("[\t ]*,[\t ]*"))
        {
            String mime = value.split("[\t ]*;[\t ]*")[0].replaceAll("[\t ]", "");

            if(mime.equals(format.getMime()) || mime.equals("*/*"))
                if("1.2".equals(getMediaTypeParameter(value, "version")))
                    return true;
        }

        return false;
    }


    /**
     * Timeout in nanoseconds from the {@code timeout} parameter (seconds, at least one), clamped to the longest one the
     * settings allow, unless they bound it by nothing (see {@link ServletSettings#maxTimeout()}); the default of the
     * settings when absent or invalid (see {@link ServletSettings#timeout()}).
     *
     * @param req the HTTP request
     * @return timeout in nanoseconds from the {@code timeout} parameter (seconds), clamped to the longest one allowed;
     *         the default when absent or invalid, 0 for none
     */
    long getTimeout(HttpServletRequest req)
    {
        String timeoutParameter = req.getParameter("timeout");

        if(timeoutParameter == null)
            return settings.timeout().toNanos();

        try
        {
            long timeout = Math.max(1l, Integer.parseInt(timeoutParameter)) * 1000000000l;
            long maxTimeout = settings.maxTimeout().toNanos();

            return maxTimeout == 0 ? timeout : Math.min(maxTimeout, timeout);
        }
        catch(NumberFormatException e)
        {
            return settings.timeout().toNanos();
        }
    }


    /**
     * Reconstructs the request URL with its query parameters, for logging.
     *
     * @param req the HTTP request
     * @return the request URL with its query parameters
     */
    private String getRequestString(HttpServletRequest req)
    {
        StringBuilder builder = new StringBuilder();

        builder.append(req.getRequestURI());

        int hasParam = 0;


        String maxrows = req.getParameter("maxrows");

        if(maxrows != null)
            builder.append((hasParam++ == 0 ? "?" : "&") + "maxrows=" + URLEncoder.encode(maxrows, UTF_8));


        String timeout = req.getParameter("timeout");

        if(timeout != null)
            builder.append((hasParam++ == 0 ? "?" : "&") + "timeout=" + URLEncoder.encode(timeout, UTF_8));


        String[] versions = req.getParameterValues("version");

        if(versions != null)
            for(String v : versions)
                builder.append((hasParam++ == 0 ? "?" : "&") + "version=" + URLEncoder.encode(v, UTF_8));


        String[] defaultGraphUris = req.getParameterValues("default-graph-uri");

        if(defaultGraphUris != null)
            for(String v : defaultGraphUris)
                builder.append((hasParam++ == 0 ? "?" : "&") + "default-graph-uri=" + URLEncoder.encode(v, UTF_8));


        String[] namedGraphUris = req.getParameterValues("named-graph-uri");

        if(namedGraphUris != null)
            for(String v : namedGraphUris)
                builder.append((hasParam++ == 0 ? "?" : "&") + "named-graph-uri=" + URLEncoder.encode(v, UTF_8));


        String query = req.getParameter("query");

        if(query != null)
            builder.append((hasParam++ == 0 ? "?" : "&") + "query=" + URLEncoder.encode(query, UTF_8));


        return builder.toString();
    }


    /**
     * Prepares and runs the query with the protocol dataset parameters and writes the result in the negotiated format;
     * errors are reported by HTTP status codes. The request of a client that closes the connection is cancelled (see
     * {@link ClientWatch}), or its result is written no further (see {@link ClientCheck}), and the request is logged
     * with the status {@link #CLIENT_CLOSED_REQUEST}. The query, the exception the query has ended by and the status
     * the request is logged with are kept in the attributes {@link #QUERY_ATTRIBUTE}, {@link #ERROR_ATTRIBUTE} and
     * {@link #STATUS_ATTRIBUTE} of the request.
     *
     * @param req the HTTP request
     * @param res the HTTP response
     * @param query the query text
     * @param defaultGraphs IRIs of the default graphs given by the protocol, or null
     * @param namedGraphs IRIs of the named graphs given by the protocol, or null
     * @param versions version labels given by the protocol (at most one is valid), or null
     * @param timeout time limit in nanoseconds, 0 for none
     * @throws IOException on output errors
     */
    private void process(HttpServletRequest req, HttpServletResponse res, String query, String[] defaultGraphs,
            String[] namedGraphs, String[] versions, long timeout) throws IOException
    {
        // whether the client has closed the connection before the response has been written
        boolean aborted = false;

        // the status of the error the query has ended by, which the response does not take once it has been committed
        int failure = 0;

        try
        {
            MDC.put("request", getRequestString(req));
            req.setAttribute(QUERY_ATTRIBUTE, query);

            if(query == null || versions != null && versions.length > 1)
            {
                res.setStatus(HttpServletResponse.SC_BAD_REQUEST);
                return;
            }

            String version = versions != null ? versions[0] : null;


            List<DataSet> dataSets = new ArrayList<>();

            try
            {
                if(defaultGraphs != null)
                    for(String defaultGraph : defaultGraphs)
                        dataSets.add(new DataSet(new IriNode(defaultGraph), true));

                if(namedGraphs != null)
                    for(String namedGraph : namedGraphs)
                        dataSets.add(new DataSet(new IriNode(namedGraph), false));
            }
            catch(IllegalArgumentException e)
            {
                res.setStatus(HttpServletResponse.SC_BAD_REQUEST);
                return;
            }


            // IOCB SPARQL protocol extension
            String warnings = req.getParameter("warnings");
            boolean includeWarnings = warnings != null ? Boolean.parseBoolean(warnings) : false;

            String reorder = req.getParameter("service-reorder");
            boolean serviceReorder = reorder != null ? Boolean.parseBoolean(reorder) :
                    sparqlConfig.getEngineSettings().serviceReorder();


            int limit = -1;

            // Virtuoso extension
            try
            {
                String value = req.getParameter("maxrows");

                if(value != null)
                    limit = Integer.parseInt(value);
            }
            catch(NumberFormatException e)
            {
            }


            try(Request request = engine.getRequest(serviceReorder);
                    ClientWatch watch = ClientWatch.start(req, request, settings.clientWatchInterval()))
            {
                try
                {
                    PreparedQuery preparedQuery = request.prepareQuery(query, dataSets, version);
                    OutputType format = detectOutputType(req, preparedQuery.getResultType());
                    List<Variable> order = format == RDF_JSON ?
                            List.of(SUBJECT.getVariable(), PREDICATE.getVariable()) : List.of();

                    // RDF 1.2 is announced in the result when the request announced SPARQL 1.2 or accepted RDF 1.2
                    boolean announce = isVersion12(preparedQuery.getVersion()) || acceptsVersion12(req, format);

                    try(Result result = request.execute(preparedQuery, order, 0, limit, settings.fetchSize(), timeout,
                            settings.sqlQuerySizeLimit()))
                    {
                        res.setContentType(announce && format.hasVersionParameter() ?
                                format.getMime() + ";version=1.2" : format.getMime());

                        PrintWriter out = res.getWriter();
                        ClientCheck client = new ClientCheck(res, out, settings);

                        switch(result.getResultType())
                        {
                            case ASK:
                                switch(format)
                                {
                                    case SPARQL_JSON:
                                        writeAskJson(out, result, includeWarnings, announce);
                                        break;
                                    case SPARQL_XML:
                                        writeAskXml(out, result, includeWarnings);
                                        break;
                                    case TSV:
                                        // non-standard extension
                                        writeAskTsv(out, result);
                                        break;
                                    case CSV:
                                        // non-standard extension
                                        writeAskCsv(out, result);
                                        break;
                                    default:
                                        res.setStatus(HttpServletResponse.SC_NOT_ACCEPTABLE);
                                        break;
                                }
                                break;

                            case SELECT:
                                switch(format)
                                {
                                    case SPARQL_JSON:
                                        writeSelectJson(out, result, client, includeWarnings, announce);
                                        break;
                                    case SPARQL_XML:
                                        writeSelectXml(out, result, client, includeWarnings);
                                        break;
                                    case TSV:
                                        writeSelectTsv(out, result, client);
                                        break;
                                    case CSV:
                                        writeSelectCsv(out, result, client);
                                        break;
                                    default:
                                        res.setStatus(HttpServletResponse.SC_NOT_ACCEPTABLE);
                                        break;
                                }
                                break;

                            case DESCRIBE:
                            case CONSTRUCT:
                                switch(format)
                                {
                                    case RDF_XML:
                                        writeGraphXml(out, result, client);
                                        break;
                                    case RDF_JSON:
                                        writeGraphJson(out, result, client);
                                        break;
                                    case TURTLE:
                                    case TRIG:
                                        writeGraphTurtle(out, result, client, engine.getConfig().getPrefixes(),
                                                announce);
                                        break;
                                    case NTRIPLES:
                                    case NQUADS:
                                        writeGraphTriples(out, result, client, announce);
                                        break;
                                    case TSV:
                                        writeGraphTsv(out, result, client);
                                        break;
                                    case CSV:
                                        writeGraphCsv(out, result, client);
                                        break;
                                    default:
                                        res.setStatus(HttpServletResponse.SC_NOT_ACCEPTABLE);
                                        break;
                                }
                                break;
                        }
                    }
                }
                catch(Exception e)
                {
                    // the watch cancels the request of a client that has closed the connection, which ends the request
                    // by an error
                    if(watch.isClosed())
                        throw new ClientAbortedException(e);

                    throw e;
                }
            }
        }
        catch(ClientAbortedException e)
        {
            // nothing can be written to a client that has closed the connection
            aborted = true;
        }
        catch(TranslateExceptions e)
        {
            req.setAttribute(ERROR_ATTRIBUTE, e);

            try
            {
                res.resetBuffer();
            }
            catch(Throwable x)
            {
            }

            failure = HttpServletResponse.SC_BAD_REQUEST;
            res.setStatus(failure);
            res.setContentType("text/plain");

            PrintWriter out = res.getWriter();

            for(TranslateMessage message : e.getMessages())
                out.println(message.getCategory().getText() + ": "
                        + (message.getRange() != null ? message.getRange() + " " : "") + message.getMessage());
        }
        catch(LimitExceedException e)
        {
            req.setAttribute(ERROR_ATTRIBUTE, e);

            try
            {
                res.resetBuffer();
            }
            catch(Throwable x)
            {
            }

            failure = HttpServletResponse.SC_SERVICE_UNAVAILABLE;
            res.setStatus(failure);
            res.setContentType("text/plain");

            PrintWriter out = res.getWriter();

            out.println(e.getMessage());
        }
        catch(ServiceException e)
        {
            req.setAttribute(ERROR_ATTRIBUTE, e);

            try
            {
                res.resetBuffer();
            }
            catch(Throwable x)
            {
            }

            failure = HttpServletResponse.SC_BAD_REQUEST;
            res.setStatus(failure);
            res.setContentType("text/plain");
            res.getWriter().println("error: " + e.getMessage());
        }
        catch(SQLException e)
        {
            req.setAttribute(ERROR_ATTRIBUTE, e);

            try
            {
                res.resetBuffer();
            }
            catch(Throwable x)
            {
            }

            if(e.getErrorCode() == 0 && "57014".equals(e.getSQLState()))
            {
                failure = HttpServletResponse.SC_REQUEST_TIMEOUT;
                res.setStatus(failure);
                res.setContentType("text/plain");
                res.getWriter().println("request timeout");
            }
            else
            {
                failure = HttpServletResponse.SC_BAD_REQUEST;
                res.setStatus(failure);
                res.setContentType("text/plain");
                res.getWriter().println("error: " + e.getClass().getCanonicalName() + ": " + e.getMessage());
            }
        }
        catch(Throwable e)
        {
            req.setAttribute(ERROR_ATTRIBUTE, e);

            System.err.println("EndpointServlet: log begin");

            if(defaultGraphs != null)
                for(String defaultGraph : defaultGraphs)
                    System.err.println("default graph: " + defaultGraph);

            if(namedGraphs != null)
                for(String namedGraph : namedGraphs)
                    System.err.println("named graph: " + namedGraph);

            System.err.println(query);
            e.printStackTrace(System.err);
            System.err.println("EndpointServlet: log end");

            try
            {
                res.resetBuffer();
            }
            catch(Throwable x)
            {
            }

            failure = HttpServletResponse.SC_INTERNAL_SERVER_ERROR;
            res.setStatus(failure);
            res.setContentType("text/plain");
            res.getWriter().println("error: " + e.getClass().getCanonicalName() + ": " + e.getMessage());
        }
        finally
        {
            int status = aborted ? CLIENT_CLOSED_REQUEST : failure != 0 ? failure : res.getStatus();

            req.setAttribute(STATUS_ATTRIBUTE, status);

            switch(status)
            {
                case HttpServletResponse.SC_OK -> logger.info(Integer.toString(status));
                case HttpServletResponse.SC_INTERNAL_SERVER_ERROR -> logger.error(Integer.toString(status));
                default -> logger.warn(Integer.toString(status));
            }

            MDC.remove("request");
        }
    }


    /**
     * Serves the page with the SPARQL editor, which the page loads from a CDN, and with the embedded styles and script
     * that set the editor up for the endpoint.
     *
     * @param res the HTTP response
     * @throws IOException on output errors
     */
    private void processHtmlRequest(HttpServletResponse res) throws IOException
    {
        res.setContentType("text/html");

        // @formatter:off
        res.getOutputStream().print(
                """
                    <!DOCTYPE html>
                    <html lang='en'>
                      <head>
                        <meta charset='utf-8'>
                        <meta name='viewport' content='width=device-width, initial-scale=1'>
                        <title>YASGUI</title>
                        <link rel='stylesheet' href='%s'>
                        <script type='module' src='%s'></script>
                        <style>
                    """.formatted(EDITOR_ICONS, EDITOR_SCRIPT));

        try(InputStream stream = getClass().getResourceAsStream("endpoint.css"))
        {
            stream.transferTo(res.getOutputStream());
        }

        res.getOutputStream().print(
                "    </style>\n" +
                "    <script>\n");

        try(InputStream stream = getClass().getResourceAsStream("endpoint.js"))
        {
            stream.transferTo(res.getOutputStream());
        }

        res.getOutputStream().print(
                """
                      </script>
                      </head>
                      <body>
                        <div id='yasgui'><ontotext-yasgui></ontotext-yasgui></div>
                      </body>
                    </html>
                    """);
        // @formatter:on
    }


    /**
     * Serves the JSON summary of the prefixes, the properties and the classes that a query editor offers to complete
     * (see {@link SparqlDatabaseConfiguration#getPropertyHints} and {@link SparqlDatabaseConfiguration#getClassHints}).
     *
     * @param res the HTTP response
     * @throws IOException on output errors
     */
    private void processInfoRequest(HttpServletResponse res) throws IOException
    {
        res.setContentType("application/json");
        res.getWriter().append(getInfo());
    }


    /**
     * The JSON summary that the {@code info} request serves, made on its first use, as the hints of the configuration
     * are asked for once.
     *
     * @return the JSON summary that the {@code info} request serves
     * @throws IOException on output errors
     */
    private synchronized String getInfo() throws IOException
    {
        if(info == null)
        {
            StringWriter text = new StringWriter();
            PrintWriter out = new PrintWriter(text);

            out.append("{\n");
            out.append("  \"prefixes\": {");

            String separator = "\n";

            for(Entry<String, String> prefix : sparqlConfig.getPrefixes().entrySet())
            {
                out.append(separator).append("    \"");
                writeJsonValue(out, prefix.getKey());
                out.append("\": \"");
                writeJsonValue(out, prefix.getValue());
                out.append("\"");
                separator = ",\n";
            }

            out.append("\n");
            out.append("  },\n");
            out.append("  \"properties\": [");
            writeJsonIris(out, sparqlConfig.getPropertyHints());
            out.append("\n");
            out.append("  ],\n");
            out.append("  \"classes\": [");
            writeJsonIris(out, sparqlConfig.getClassHints());
            out.append("\n");
            out.append("  ]\n");
            out.append("}");
            out.flush();

            info = text.toString();
        }

        return info;
    }


    /**
     * Writes the elements of a JSON array of the IRIs, sorted by their texts, each on a line of its own.
     *
     * @param out the output writer
     * @param iris the IRIs
     * @throws IOException on output errors
     */
    private static void writeJsonIris(PrintWriter out, Collection<Iri> iris) throws IOException
    {
        String separator = "\n";

        for(String iri : iris.stream().map(Iri::getValue).sorted().toList())
        {
            out.append(separator).append("    \"");
            writeJsonValue(out, iri);
            out.append("\"");
            separator = ",\n";
        }
    }


    /**
     * True for a request with the {@code info} parameter and no query.
     *
     * @param req the HTTP request
     * @return true for a request with the {@code info} parameter and no query, false otherwise
     */
    private static boolean isInfoRequest(HttpServletRequest req)
    {
        if(req.getParameter("info") != null && req.getParameter("query") == null)
            return true;

        return false;
    }


    /**
     * True for a browser request without a query, {@code format} or {@code info} parameter.
     *
     * @param req the HTTP request
     * @return true for a browser request without a query, {@code format} or {@code info} parameter, false otherwise
     */
    private static boolean isHtmlRequest(HttpServletRequest req)
    {
        if(req.getParameter("info") != null)
            return false;

        if(req.getParameter("format") != null)
            return false;

        if(req.getHeader("accept") == null)
            return true;


        String accepts = req.getHeader("accept");
        boolean html = false;
        double quality = 0;

        // to not split around a comma inside quotation marks
        accepts = accepts.replaceAll("\"[^\"]*\"", "");

        for(String value : accepts.split("[\t ]*,[\t ]*"))
        {
            String[] parts = value.split("[\t ]*;[\t ]*");

            if(parts.length == 0)
                continue;

            double qvalue = 1;

            for(int i = 1; i < parts.length; i++)
                if(parts[i].matches("q=(0(\\.[0-9]{0,3})?|1(\\.0{0,3})?)[\\t ]*"))
                    qvalue = Double.parseDouble(parts[i].substring(2).replaceAll("[\t ]", ""));

            if(qvalue == 0 || qvalue <= quality)
                continue;

            String mime = parts[0].replaceAll("[\t ]", "");

            if(mime.equals("text/html") || mime.equals("text/*") || mime.equals("*/*"))
            {
                html = true;
                quality = qvalue;
            }
            else if(OutputType.getOutputType(mime, null) != OutputType.NONE)
            {
                html = false;
                quality = qvalue;
            }
        }

        if(quality == 0)
            return true;

        return html;
    }


    /**
     * Chooses the serialisation: from the {@code format} parameter (short names or a MIME type), else from the Accept
     * header by quality, else the XML default of the result form.
     *
     * @param req the HTTP request
     * @param form the result form
     * @return the output type
     */
    private static OutputType detectOutputType(HttpServletRequest req, ResultType form)
    {
        String format = req.getParameter("format");

        if(format != null)
        {
            // extension for compatibility with sparqlwrapper

            if(form == ResultType.ASK || form == ResultType.SELECT)
            {
                switch(format)
                {
                    case "xml":
                        return OutputType.SPARQL_XML;
                    case "json":
                        return OutputType.SPARQL_JSON;
                    case "csv":
                        return OutputType.CSV;
                    case "tsv":
                        return OutputType.TSV;
                }
            }
            else if(form == ResultType.CONSTRUCT || form == ResultType.DESCRIBE)
            {
                switch(format)
                {
                    case "rdf":
                    case "xml":
                    case "rdf+xml":
                        return OutputType.RDF_XML;
                    case "json":
                        return OutputType.RDF_JSON;
                    case "turtle":
                        return OutputType.TURTLE;
                    case "n3":
                        return OutputType.NTRIPLES;
                    case "csv":
                        return OutputType.CSV;
                    case "tsv":
                        return OutputType.TSV;
                }
            }


            // IOCB SPARQL protocol extension

            OutputType type = detectOutputTypeFromMIME(form, format);

            if(type != OutputType.NONE)
                return type;
        }


        String accept = req.getHeader("accept");

        if(accept != null)
            return detectOutputTypeFromMIME(form, accept);
        else if(form == ResultType.ASK || form == ResultType.SELECT)
            return OutputType.SPARQL_XML;
        else
            return OutputType.RDF_XML;
    }


    /**
     * Best output type for the result form among the MIME types of an Accept-style list, honouring quality values.
     *
     * @param form the result form
     * @param accepts the Accept header value
     * @return best output type for the result form among the MIME types of an Accept-style list, honouring quality
     *         values
     */
    private static OutputType detectOutputTypeFromMIME(ResultType form, String accepts)
    {
        OutputType type = OutputType.NONE;
        double quality = 0;

        // to not split around a comma inside quotation marks
        accepts = accepts.replaceAll("\"[^\"]*\"", "");

        for(String value : accepts.split("[\t ]*,[\t ]*"))
        {
            String[] parts = value.split("[\t ]*;[\t ]*");

            if(parts.length == 0)
                continue;

            double qvalue = 1;

            for(int i = 1; i < parts.length; i++)
                if(parts[i].matches("q=(0(\\.[0-9]{0,3})?|1(\\.0{0,3})?)[\\t ]*"))
                    qvalue = Double.parseDouble(parts[i].substring(2).replaceAll("[\t ]", ""));

            if(qvalue == 0 || qvalue <= quality)
                continue;

            String mime = parts[0].replaceAll("[\t ]", "");
            OutputType detected = OutputType.getOutputType(mime, form);

            if(detected != OutputType.NONE)
            {
                type = detected;
                quality = qvalue;
            }
            else if(mime.equals("text/*"))
            {
                quality = qvalue;
                type = OutputType.TSV;
            }
            else if(mime.equals("*") || mime.equals("*/*") || mime.equals("application/*"))
            {
                quality = qvalue;
                type = form == ResultType.ASK || form == ResultType.SELECT ? OutputType.SPARQL_XML : OutputType.RDF_XML;
            }
        }

        return type;
    }


    /**
     * Writes SELECT results in the SPARQL XML format, optionally with the warnings.
     *
     * @param out the output writer
     * @param result the result to write
     * @param client the check that the client still takes the response
     * @param includeWarnings whether to include the statement warnings
     * @throws IOException on output errors
     * @throws SQLException on database errors
     */
    private static void writeSelectXml(PrintWriter out, Result result, ClientCheck client, boolean includeWarnings)
            throws IOException, SQLException
    {
        out.println("<?xml version=\"1.0\"?>");
        out.println("<sparql xmlns=\"http://www.w3.org/2005/sparql-results#\">");

        out.println("\t<head>");

        for(Variable head : result.getHeads())
        {
            out.print("\t\t<variable name=\"");
            writeXmlAttributeValue(out, head.getName());
            out.println("\"/>");
        }

        out.println("\t</head>");

        out.println("\t<results>");

        while(client.next(result))
        {
            out.println("\t\t<result>");

            for(int i = 0; i < result.getHeads().size(); i++)
            {
                RdfTerm term = result.get(i);

                if(term == null)
                    continue;


                out.print("\t\t\t<binding name=\"");
                writeXmlAttributeValue(out, result.getHeads().get(i).getName());
                out.print("\">");
                writeXmlNode(out, term);
                out.println("</binding>");
            }

            out.println("\t\t</result>");
        }

        out.println("\t</results>");

        if(includeWarnings)
        {
            out.println("\t<warnings>");

            for(String warning : result.getWarnings())
            {
                out.print("\t\t<warning>");
                writeXmlValue(out, warning);
                out.println("</warning>");
            }

            out.println("\t</warnings>");
        }

        out.println("</sparql>");
    }


    /**
     * Writes SELECT results in the SPARQL JSON format, optionally with the warnings.
     *
     * @param out the output writer
     * @param result the result to write
     * @param client the check that the client still takes the response
     * @param includeWarnings whether to include the statement warnings
     * @param announceVersion whether to announce RDF 1.2 by the {@code version} member of the head
     * @throws IOException on output errors
     * @throws SQLException on database errors
     */
    private static void writeSelectJson(PrintWriter out, Result result, ClientCheck client, boolean includeWarnings,
            boolean announceVersion) throws IOException, SQLException
    {
        out.print("{\n\t\"head\": { \"vars\": [ ");

        boolean hasHead = false;

        for(Variable head : result.getHeads())
        {
            if(hasHead)
                out.print(", ");
            else
                hasHead = true;

            out.print('"');
            writeJsonValue(out, head.getName());
            out.print('"');
        }

        out.println(" ]" + (announceVersion ? ", \"version\": \"1.2\"" : "") + " },\n\t\"results\": { \"bindings\": [");


        boolean hasResult = false;

        while(client.next(result))
        {
            if(hasResult)
                out.println(",");
            else
                hasResult = true;

            out.println("\t{");

            boolean hasResultHead = false;

            for(int i = 0; i < result.getHeads().size(); i++)
            {
                RdfTerm term = result.get(i);

                if(term == null)
                    continue;

                if(hasResultHead)
                    out.println(',');
                else
                    hasResultHead = true;

                out.print("\t\t\"");
                writeJsonValue(out, result.getHeads().get(i).getName());
                out.print("\": ");
                writeJsonNode(out, term);
            }

            out.print("\n\t}");
        }

        out.print("\n\t]}");

        if(includeWarnings)
        {
            out.print(",\n\t\"warnings\": { \"messages\": [\n");

            boolean hasWarning = false;

            for(String warning : result.getWarnings())
            {
                if(hasWarning)
                    out.print(",\n");
                else
                    hasWarning = true;

                out.print("\t\t\"");
                writeJsonValue(out, warning);
                out.print("\"");
            }

            out.print("\n\t]}");
        }

        out.print("\n}");
    }


    /**
     * Writes SELECT results as TSV: the header names the variables as a query writes them, with the question mark, and
     * the lines end by a line feed (unlike those of CSV, which names the variables without it and ends the lines by
     * CRLF).
     *
     * @param out the output writer
     * @param result the result to write
     * @param client the check that the client still takes the response
     * @throws IOException on output errors
     * @throws SQLException on database errors
     */
    private static void writeSelectTsv(PrintWriter out, Result result, ClientCheck client)
            throws IOException, SQLException
    {
        boolean hasHead = false;

        for(Variable head : result.getHeads())
        {
            if(hasHead)
                out.print("\t");
            else
                hasHead = true;

            out.print('?');
            writeTsvValue(out, head.getName());
        }

        out.print('\n');


        while(client.next(result))
        {
            boolean hasResult = false;

            for(int i = 0; i < result.getHeads().size(); i++)
            {
                if(hasResult)
                    out.print('\t');
                else
                    hasResult = true;

                writeTripleNode(out, result.get(i));
            }

            out.print('\n');
        }
    }


    /**
     * Writes SELECT results as CSV.
     *
     * @param out the output writer
     * @param result the result to write
     * @param client the check that the client still takes the response
     * @throws IOException on output errors
     * @throws SQLException on database errors
     */
    private static void writeSelectCsv(PrintWriter out, Result result, ClientCheck client)
            throws IOException, SQLException
    {
        boolean hasHead = false;

        for(Variable head : result.getHeads())
        {
            if(hasHead)
                out.print(",");
            else
                hasHead = true;

            writeCsvValue(out, head.getName());
        }

        out.print("\r\n");


        while(client.next(result))
        {
            boolean hasResult = false;

            for(int i = 0; i < result.getHeads().size(); i++)
            {
                if(hasResult)
                    out.print(',');
                else
                    hasResult = true;

                RdfTerm term = result.get(i);

                if(term != null)
                    writeCsvNode(out, term);
            }

            out.print("\r\n");
        }
    }


    /**
     * Writes an ASK result in the SPARQL XML format, optionally with the warnings.
     *
     * @param out the output writer
     * @param result the result to write
     * @param includeWarnings whether to include the statement warnings
     * @throws IOException on output errors
     * @throws SQLException on database errors
     */
    private static void writeAskXml(PrintWriter out, Result result, boolean includeWarnings)
            throws IOException, SQLException
    {
        result.next();

        out.println("<?xml version=\"1.0\"?>");
        out.println("<sparql xmlns=\"http://www.w3.org/2005/sparql-results#\">");
        out.println("\t<head></head>");
        out.println("\t<boolean>" + ((Literal) result.get(0)).getValue() + "</boolean>");
        out.println("</sparql>");
    }


    /**
     * Writes an ASK result in the SPARQL JSON format, optionally with the warnings.
     *
     * @param out the output writer
     * @param result the result to write
     * @param includeWarnings whether to include the statement warnings
     * @param announceVersion whether to announce RDF 1.2 by the {@code version} member of the head
     * @throws IOException on output errors
     * @throws SQLException on database errors
     */
    private static void writeAskJson(PrintWriter out, Result result, boolean includeWarnings, boolean announceVersion)
            throws IOException, SQLException
    {
        result.next();

        out.println("{");
        out.println("\t\"head\": { " + (announceVersion ? "\"version\": \"1.2\" " : "") + "},");
        out.println("\t\"boolean\": " + ((Literal) result.get(0)).getValue());
        out.println("}");
    }


    /**
     * Writes an ASK result as TSV (non-standard): as the result of a SELECT query that binds the variable {@code bool}
     * to the boolean (see {@link #writeSelectTsv}).
     *
     * @param out the output writer
     * @param result the result to write
     * @throws IOException on output errors
     * @throws SQLException on database errors
     */
    private static void writeAskTsv(PrintWriter out, Result result) throws IOException, SQLException
    {
        result.next();

        out.print("?bool\n");
        writeTripleNode(out, result.get(0));
        out.print('\n');
    }


    /**
     * Writes an ASK result as CSV (non-standard): as the result of a SELECT query that binds the variable {@code bool}
     * to the boolean (see {@link #writeSelectCsv}).
     *
     * @param out the output writer
     * @param result the result to write
     * @throws IOException on output errors
     * @throws SQLException on database errors
     */
    private static void writeAskCsv(PrintWriter out, Result result) throws IOException, SQLException
    {
        result.next();

        out.print("bool\r\n");
        writeCsvNode(out, result.get(0));
        out.print("\r\n");
    }


    /**
     * Writes a graph result as RDF/XML, grouping triples by subject.
     *
     * @param out the output writer
     * @param result the result to write
     * @param client the check that the client still takes the response
     * @throws IOException on output errors
     * @throws SQLException on database errors
     */
    private static void writeGraphXml(PrintWriter out, Result result, ClientCheck client)
            throws IOException, SQLException
    {
        RdfTerm subject = null;

        out.println("<?xml version=\"1.0\" encoding=\"UTF-8\"?>");
        out.println("<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">");


        while(client.next(result))
        {
            if(!result.get(0).equals(subject))
            {
                if(subject != null)
                    out.println("\t</rdf:Description>");

                subject = result.get(0);

                writeXmlDescriptionStart(out, subject, "\t");
            }

            writeXmlProperty(out, result.get(1), result.get(2), "\t\t");
        }

        if(subject != null)
            out.println("\t</rdf:Description>");

        out.println("</rdf:RDF>");
    }


    /**
     * Writes the opening tag of an RDF/XML description of the subject, which must be an IRI or a blank node.
     *
     * @param out the output writer
     * @param subject the subject
     * @param indent indentation of the tag
     * @throws IOException on output errors
     */
    private static void writeXmlDescriptionStart(PrintWriter out, RdfTerm subject, String indent) throws IOException
    {
        out.print(indent);
        out.print("<rdf:Description ");

        if(subject instanceof Iri iri)
        {
            out.print("rdf:about=\"");
            writeXmlAttributeValue(out, iri.getValue());
        }
        else if(subject instanceof BlankNode bnode)
        {
            out.print("rdf:nodeID=\"");
            writeXmlAttributeValue(out, bnode.getLabel());
        }
        else
        {
            throw new IllegalArgumentException();
        }

        out.println("\">");
    }


    /**
     * Writes an RDF/XML property element; the predicate must be an IRI. A triple term object is written as a nested
     * description with {@code rdf:parseType="Triple"}, a literal with a base direction with {@code its:dir}; the RDF
     * 1.2 version and the ITS namespace are announced on these elements only, so that graphs without such terms keep
     * the RDF 1.1 form.
     *
     * @param out the output writer
     * @param predicate the predicate
     * @param object the object
     * @param indent indentation of the element
     * @throws IOException on output errors
     */
    private static void writeXmlProperty(PrintWriter out, RdfTerm predicate, RdfTerm object, String indent)
            throws IOException
    {
        if(!(predicate instanceof Iri iri))
            throw new IllegalArgumentException();

        String prefix = iri.getValue().replaceAll("[_a-zA-Z][_a-zA-Z0-9]*$", "");
        String name = iri.getValue().substring(prefix.length());

        out.print(indent);
        out.print("<p:");
        out.print(name);
        out.print(" xmlns:p=\"");
        writeXmlAttributeValue(out, prefix);
        out.print("\"");

        if(object instanceof Iri value)
        {
            out.print(" rdf:resource=\"");
            writeXmlAttributeValue(out, value.getValue());
            out.println("\"/>");
        }
        else if(object instanceof BlankNode node)
        {
            out.print(" rdf:nodeID=\"");
            writeXmlAttributeValue(out, node.getLabel());
            out.println("\"/>");
        }
        else if(object instanceof LangStringLiteral literal)
        {
            out.print(" xml:lang=\"");
            writeXmlAttributeValue(out, literal.getTag());
            out.print("\">");
            writeXmlValue(out, literal.getValue());
            out.print("</p:");
            out.print(name);
            out.println(">");
        }
        else if(object instanceof DirLangStringLiteral literal)
        {
            out.print(" xmlns:its=\"http://www.w3.org/2005/11/its\" rdf:version=\"1.2\" its:version=\"2.0\"");
            out.print(" xml:lang=\"");
            writeXmlAttributeValue(out, literal.getTag());
            out.print("\" its:dir=\"");
            writeXmlAttributeValue(out, literal.getDirection().getText());
            out.print("\">");
            writeXmlValue(out, literal.getValue());
            out.print("</p:");
            out.print(name);
            out.println(">");
        }
        else if(object instanceof TypedLiteral literal)
        {
            out.print(" rdf:datatype=\"");
            writeXmlAttributeValue(out, literal.getType().getValue());
            out.print("\">");
            writeXmlValue(out, literal.getValue());
            out.print("</p:");
            out.print(name);
            out.println(">");
        }
        else if(object instanceof TripleTerm triple)
        {
            out.println(" rdf:version=\"1.2\" rdf:parseType=\"Triple\">");
            writeXmlDescriptionStart(out, triple.getSubject(), indent + "\t");
            writeXmlProperty(out, triple.getPredicate(), triple.getObject(), indent + "\t\t");
            out.print(indent);
            out.println("\t</rdf:Description>");
            out.print(indent);
            out.print("</p:");
            out.print(name);
            out.println(">");
        }
        else
        {
            throw new IllegalArgumentException();
        }
    }


    /**
     * Writes a graph result as RDF/JSON; the rows must be ordered by subject and predicate.
     *
     * @param out the output writer
     * @param result the result to write
     * @param client the check that the client still takes the response
     * @throws IOException on output errors
     * @throws SQLException on database errors
     */
    private static void writeGraphJson(PrintWriter out, Result result, ClientCheck client)
            throws IOException, SQLException
    {
        RdfTerm subject = null;
        Iri predicate = null;

        out.println("{");

        while(client.next(result))
        {
            if(!result.get(0).equals(subject))
            {
                if(subject != null)
                    out.println("\n\t\t]\n\t},");

                subject = result.get(0);
                predicate = null;

                out.print("\t\"");

                if(subject instanceof Iri iri)
                    writeJsonValue(out, iri.getValue());
                else
                    writeJsonValue(out, ((BlankNode) subject).getLabel());

                out.println("\" : {");
            }

            if(!result.get(1).equals(predicate))
            {
                if(predicate != null)
                    out.println("\n\t\t],");

                predicate = (Iri) result.get(1);

                out.print("\t\t\"");
                writeJsonValue(out, predicate.getValue());
                out.println("\" : [");
            }
            else
            {
                out.println(",");
            }

            out.print("\t\t\t");
            writeJsonNode(out, result.get(2));
        }

        if(predicate != null)
            out.print("\n\t\t]");

        if(subject != null)
            out.print("\n\t}");

        out.println("\n}");
    }


    /**
     * Writes a graph result as Turtle, grouping triples by subject and abbreviating IRIs by the configured prefixes.
     *
     * @param out the output writer
     * @param result the result to write
     * @param client the check that the client still takes the response
     * @param systemPrefixes prefixes for abbreviating IRIs
     * @param announceVersion whether to announce RDF 1.2 by the VERSION directive
     * @throws IOException on output errors
     * @throws SQLException on database errors
     */
    private static void writeGraphTurtle(PrintWriter out, Result result, ClientCheck client,
            Map<String, String> systemPrefixes, boolean announceVersion) throws IOException, SQLException
    {
        if(announceVersion)
            out.println("VERSION \"1.2\"");

        Map<String, String> prefixes = new HashMap<>();

        RdfTerm subject = null;
        RdfTerm predicate = null;

        while(client.next(result))
        {
            if(!result.get(0).equals(subject))
            {
                if(subject != null)
                    out.print(" .\n");

                subject = result.get(0);
                predicate = null;

                writeTripleNode(out, subject, prefixes);
                out.print(" ");
            }

            if(!result.get(1).equals(predicate))
            {
                if(predicate != null)
                    out.print(";\n\t");

                predicate = result.get(1);

                writeTripleNode(out, predicate, prefixes);
                out.print(" ");
            }
            else
            {
                out.print(",\n\t\t");
            }

            writeTripleNode(out, result.get(2), prefixes);
        }

        if(subject != null)
            out.print(" .\n");
    }


    /**
     * Writes a graph result as N-Triples (also used for N-Quads and TriG).
     *
     * @param out the output writer
     * @param result the result to write
     * @param client the check that the client still takes the response
     * @param announceVersion whether to announce RDF 1.2 by the VERSION directive
     * @throws IOException on output errors
     * @throws SQLException on database errors
     */
    private static void writeGraphTriples(PrintWriter out, Result result, ClientCheck client, boolean announceVersion)
            throws IOException, SQLException
    {
        if(announceVersion)
            out.println("VERSION \"1.2\"");

        while(client.next(result))
        {
            writeTripleNode(out, result.get(0));
            out.print(' ');
            writeTripleNode(out, result.get(1));
            out.print(' ');
            writeTripleNode(out, result.get(2));
            out.println('.');
        }
    }


    /**
     * Writes a graph result as TSV (non-standard): the triples as the solutions of the variables {@code subject},
     * {@code predicate} and {@code object}, in the form of the SELECT results (see {@link #writeSelectTsv}).
     *
     * @param out the output writer
     * @param result the result to write
     * @param client the check that the client still takes the response
     * @throws IOException on output errors
     * @throws SQLException on database errors
     */
    private static void writeGraphTsv(PrintWriter out, Result result, ClientCheck client)
            throws IOException, SQLException
    {
        out.print("?subject\t?predicate\t?object\n");

        while(client.next(result))
        {
            writeTripleNode(out, result.get(0));
            out.print('\t');
            writeTripleNode(out, result.get(1));
            out.print('\t');
            writeTripleNode(out, result.get(2));
            out.print('\n');
        }
    }


    /**
     * Writes a graph result as CSV.
     *
     * @param out the output writer
     * @param result the result to write
     * @param client the check that the client still takes the response
     * @throws IOException on output errors
     * @throws SQLException on database errors
     */
    private static void writeGraphCsv(PrintWriter out, Result result, ClientCheck client)
            throws IOException, SQLException
    {
        out.print("subject,predicate,object\r\n");

        while(client.next(result))
        {
            writeCsvNode(out, result.get(0));
            out.print(',');
            writeCsvNode(out, result.get(1));
            out.print(',');
            writeCsvNode(out, result.get(2));
            out.print("\r\n");
        }
    }


    /**
     * Writes a term as the content of a SPARQL XML result binding; a triple term is written as a {@code triple} element
     * with the components written recursively, and a literal with a base direction declares the ITS namespace of its
     * {@code its:dir} attribute itself, so that results without such literals keep the SPARQL 1.1 form.
     *
     * @param out the output writer
     * @param term the RDF term
     * @throws IOException on output errors
     */
    private static void writeXmlNode(PrintWriter out, RdfTerm term) throws IOException
    {
        if(term instanceof Iri iri)
        {
            out.print("<uri>");
            writeXmlValue(out, iri.getValue());
            out.print("</uri>");
        }
        else if(term instanceof LangStringLiteral literal)
        {
            out.print("<literal xml:lang=\"");
            writeXmlAttributeValue(out, literal.getTag());
            out.print("\">");
            writeXmlValue(out, literal.getValue());
            out.print("</literal>");
        }
        else if(term instanceof DirLangStringLiteral literal)
        {
            out.print("<literal xmlns:its=\"http://www.w3.org/2005/11/its\" its:version=\"2.0\" xml:lang=\"");
            writeXmlAttributeValue(out, literal.getTag());
            out.print("\" its:dir=\"");
            writeXmlAttributeValue(out, literal.getDirection().getText());
            out.print("\">");
            writeXmlValue(out, literal.getValue());
            out.print("</literal>");
        }
        else if(term instanceof TypedLiteral literal)
        {
            out.print("<literal datatype=\"");
            writeXmlAttributeValue(out, literal.getType().getValue());
            out.print("\">");
            writeXmlValue(out, literal.getValue());
            out.print("</literal>");
        }
        else if(term instanceof BlankNode bnode)
        {
            out.print("<bnode>");
            writeXmlValue(out, bnode.getLabel());
            out.print("</bnode>");
        }
        else if(term instanceof TripleTerm triple)
        {
            out.print("<triple><subject>");
            writeXmlNode(out, triple.getSubject());
            out.print("</subject><predicate>");
            writeXmlNode(out, triple.getPredicate());
            out.print("</predicate><object>");
            writeXmlNode(out, triple.getObject());
            out.print("</object></triple>");
        }
    }


    /**
     * Writes a term as a SPARQL JSON result value object; a triple term is written as an object of type {@code triple}
     * whose value holds the components written recursively.
     *
     * @param out the output writer
     * @param term the RDF term
     * @throws IOException on output errors
     */
    private static void writeJsonNode(PrintWriter out, RdfTerm term) throws IOException
    {
        out.print("{ \"type\": ");

        if(term instanceof Iri iri)
        {
            out.print("\"uri\", \"value\": \"");
            writeJsonValue(out, iri.getValue());
            out.print('"');
        }
        else if(term instanceof LangStringLiteral literal)
        {
            out.print("\"literal\", \"value\": \"");
            writeJsonValue(out, literal.getValue());
            out.print("\", \"xml:lang\": \"");
            writeJsonValue(out, literal.getTag());
            out.print('"');
        }
        else if(term instanceof DirLangStringLiteral literal)
        {
            out.print("\"literal\", \"value\": \"");
            writeJsonValue(out, literal.getValue());
            out.print("\", \"xml:lang\": \"");
            writeJsonValue(out, literal.getTag());
            out.print("\", \"its:dir\": \"");
            writeJsonValue(out, literal.getDirection().getText());
            out.print('"');
        }
        else if(term instanceof TypedLiteral literal)
        {
            out.print("\"literal\", \"value\": \"");
            writeJsonValue(out, literal.getValue());
            out.print("\", \"datatype\": \"");
            writeJsonValue(out, literal.getType().getValue());
            out.print('"');
        }
        else if(term instanceof BlankNode bnode)
        {
            out.print("\"bnode\", \"value\": \"");
            writeJsonValue(out, bnode.getLabel());
            out.print('"');
        }
        else if(term instanceof TripleTerm triple)
        {
            out.print("\"triple\", \"value\": { \"subject\": ");
            writeJsonNode(out, triple.getSubject());
            out.print(", \"predicate\": ");
            writeJsonNode(out, triple.getPredicate());
            out.print(", \"object\": ");
            writeJsonNode(out, triple.getObject());
            out.print(" }");
        }

        out.print(" }");
    }


    /**
     * Writes a term in N-Triples syntax; a triple term is written as {@code <<( subject predicate object )>>}.
     *
     * @param out the output writer
     * @param term the RDF term
     * @throws IOException on output errors
     */
    private static void writeTripleNode(PrintWriter out, RdfTerm term) throws IOException
    {
        if(term instanceof Iri iri)
        {
            out.print('<');
            writeTsvIriValue(out, iri.getValue());
            out.print('>');
        }
        else if(term instanceof LangStringLiteral literal)
        {
            out.print('"');
            writeTsvLiteralValue(out, literal.getValue());
            out.print("\"@");
            writeTsvValue(out, literal.getTag());
        }
        else if(term instanceof DirLangStringLiteral literal)
        {
            out.print('"');
            writeTsvLiteralValue(out, literal.getValue());
            out.print("\"@");
            writeTsvValue(out, literal.getTag());
            out.print("--");
            writeTsvValue(out, literal.getDirection().getText());
        }
        else if(term instanceof TypedLiteral literal)
        {
            out.print('"');
            writeTsvLiteralValue(out, literal.getValue());
            out.print("\"^^<");
            writeTsvIriValue(out, literal.getType().getValue());
            out.print('>');
        }
        else if(term instanceof BlankNode bnode)
        {
            out.print("_:");
            writeTsvValue(out, bnode.getLabel());
        }
        else if(term instanceof TripleTerm triple)
        {
            out.print("<<( ");
            writeTripleNode(out, triple.getSubject());
            out.print(' ');
            writeTripleNode(out, triple.getPredicate());
            out.print(' ');
            writeTripleNode(out, triple.getObject());
            out.print(" )>>");
        }
    }


    /**
     * Writes a term in Turtle syntax, abbreviating IRIs by the prefixes.
     *
     * @param out the output writer
     * @param term the RDF term
     * @param prefixes prefixes by name
     * @throws IOException on output errors
     */
    private static void writeTripleNode(PrintWriter out, RdfTerm term, Map<String, String> prefixes) throws IOException
    {
        if(term instanceof Iri iri)
        {
            writeTripleIri(out, iri, prefixes);
        }
        else if(term instanceof TypedLiteral literal)
        {
            out.print('"');
            writeTsvLiteralValue(out, literal.getValue());
            out.print("\"^^");
            writeTripleIri(out, literal.getType(), prefixes);
        }
        else if(term instanceof TripleTerm triple)
        {
            out.print("<<( ");
            writeTripleNode(out, triple.getSubject(), prefixes);
            out.print(' ');
            writeTripleNode(out, triple.getPredicate(), prefixes);
            out.print(' ');
            writeTripleNode(out, triple.getObject(), prefixes);
            out.print(" )>>");
        }
        else
        {
            writeTripleNode(out, term);
        }
    }


    /**
     * Writes an IRI as a prefixed name when a prefix applies, otherwise in angle brackets.
     *
     * @param out the output writer
     * @param node the AST node
     * @param prefixes prefixes by name
     * @throws IOException on output errors
     */
    private static void writeTripleIri(PrintWriter out, Iri node, Map<String, String> prefixes) throws IOException
    {
        String iri = node.getValue();

        for(Entry<String, String> prefix : prefixes.entrySet())
        {
            if(iri.startsWith(prefix.getValue()))
            {
                String name = iri.substring(prefix.getValue().length());

                if(name.matches("[_a-zA-Z][_a-zA-Z0-9]*"))
                {
                    out.print(prefix.getKey());
                    out.print(':');
                    out.print(name);
                    return;
                }
            }
        }

        writeTripleNode(out, node);
    }


    /**
     * Writes a term as a CSV field (IRIs and blank nodes as they are, literals by their lexical form, triple terms as
     * {@code <<( subject predicate object )>>}).
     *
     * @param out the output writer
     * @param term the RDF term
     * @throws IOException on output errors
     */
    private static void writeCsvNode(PrintWriter out, RdfTerm term) throws IOException
    {
        if(term instanceof Iri iri)
        {
            writeCsvValue(out, iri.getValue());
        }
        else if(term instanceof Literal literal)
        {
            writeCsvValue(out, literal.getValue());
        }
        else if(term instanceof BlankNode bnode)
        {
            writeCsvValue(out, "_:" + bnode.getLabel());
        }
        else if(term instanceof TripleTerm triple)
        {
            writeCsvTripleTerm(out, triple, 1);
        }
    }


    /**
     * Writes a triple term as a CSV field: {@code <<( subject predicate object )>>} with the components written
     * recursively, quoted as a whole when it contains a special character. The quoting is applied at every level of
     * nesting, so {@code multiplicity} gives the number of quotation marks that denote one quotation mark at this
     * level: one for a field of the results table, doubled by every enclosing quoted field.
     *
     * @param out the output writer
     * @param triple the triple term
     * @param multiplicity number of quotation marks denoting one quotation mark at this level of nesting
     * @throws IOException on output errors
     */
    private static void writeCsvTripleTerm(PrintWriter out, TripleTerm triple, int multiplicity) throws IOException
    {
        boolean quoted = requiresCsvQuoting(triple);
        int inner = quoted ? 2 * multiplicity : multiplicity;

        if(quoted)
            writeCsvQuotationMark(out, multiplicity);

        out.print("<<( ");
        writeCsvTripleTermComponent(out, triple.getSubject(), inner);
        out.print(' ');
        writeCsvTripleTermComponent(out, triple.getPredicate(), inner);
        out.print(' ');
        writeCsvTripleTermComponent(out, triple.getObject(), inner);
        out.print(" )>>");

        if(quoted)
            writeCsvQuotationMark(out, multiplicity);
    }


    /**
     * Writes a component of a triple term, see {@link #writeCsvTripleTerm}: an IRI or a blank node as a field, a
     * literal always quoted, a nested triple term recursively.
     *
     * @param out the output writer
     * @param term the component
     * @param multiplicity number of quotation marks denoting one quotation mark at this level of nesting
     * @throws IOException on output errors
     */
    private static void writeCsvTripleTermComponent(PrintWriter out, RdfTerm term, int multiplicity) throws IOException
    {
        if(term instanceof Iri iri)
            writeCsvValue(out, iri.getValue(), multiplicity);
        else if(term instanceof Literal literal)
            writeCsvQuotedValue(out, literal.getValue(), multiplicity);
        else if(term instanceof BlankNode bnode)
            writeCsvValue(out, "_:" + bnode.getLabel(), multiplicity);
        else if(term instanceof TripleTerm triple)
            writeCsvTripleTerm(out, triple, multiplicity);
        else
            throw new IllegalArgumentException();
    }


    /**
     * True if the triple term written as a CSV field has to be quoted: it contains a literal (always quoted), a nested
     * triple term that has to be quoted, or an IRI or a blank node with a special character.
     *
     * @param triple the triple term
     * @return true if the triple term written as a CSV field has to be quoted, false otherwise
     */
    private static boolean requiresCsvQuoting(TripleTerm triple)
    {
        for(RdfTerm term : List.of(triple.getSubject(), triple.getPredicate(), triple.getObject()))
        {
            if(term instanceof Iri iri && requiresCsvQuoting(iri.getValue()))
                return true;
            else if(term instanceof Literal)
                return true;
            else if(term instanceof BlankNode bnode && requiresCsvQuoting(bnode.getLabel()))
                return true;
            else if(term instanceof TripleTerm nested && requiresCsvQuoting(nested))
                return true;
        }

        return false;
    }


    /**
     * Writes text as the content of an XML element: the markup characters are escaped, and a carriage return is written
     * as a character reference, because a parser reads a literal one as a line feed. XML 1.0 has no way of writing the
     * other control characters (but the tabulator and the line feed), so they are written as they are and a document
     * holding them is not well-formed.
     *
     * @param out the output writer
     * @param value the value
     * @throws IOException on output errors
     */
    private static void writeXmlValue(PrintWriter out, String value) throws IOException
    {
        writeXmlValue(out, value, false);
    }


    /**
     * Writes text as the value of an XML attribute: besides what {@link #writeXmlValue(PrintWriter, String)} escapes, a
     * tabulator and a line feed are written as character references, because a parser reads literal ones as spaces.
     *
     * @param out the output writer
     * @param value the value
     * @throws IOException on output errors
     */
    private static void writeXmlAttributeValue(PrintWriter out, String value) throws IOException
    {
        writeXmlValue(out, value, true);
    }


    /**
     * Writes text with the characters escaped that have a meaning in XML or that an XML parser would not read back.
     *
     * @param out the output writer
     * @param value the value
     * @param attribute whether the text is the value of an attribute
     * @throws IOException on output errors
     */
    private static void writeXmlValue(PrintWriter out, String value, boolean attribute) throws IOException
    {
        for(char val : value.toCharArray())
        {
            if(val == '"')
                out.print("&quot;");
            else if(val == '\'')
                out.print("&apos;");
            else if(val == '<')
                out.print("&lt;");
            else if(val == '>')
                out.print("&gt;");
            else if(val == '&')
                out.print("&amp;");
            else if(val == '\r')
                out.print("&#xD;");
            else if(val == '\t' && attribute)
                out.print("&#x9;");
            else if(val == '\n' && attribute)
                out.print("&#xA;");
            else
                out.print(val);
        }
    }


    /**
     * Writes text as the content of a JSON string: the quotation mark, the reverse solidus and the control characters
     * below U+0020 are escaped.
     *
     * @param out the output writer
     * @param value the value
     * @throws IOException on output errors
     */
    private static void writeJsonValue(PrintWriter out, String value) throws IOException
    {
        for(char val : value.toCharArray())
        {
            if(val == '"')
                out.print("\\\"");
            else if(val == '\\')
                out.print("\\\\");
            else if(val == '\n')
                out.print("\\n");
            else if(val >= 32)
                out.print(val);
            else
                out.printf("\\u%04X", (int) val);
        }
    }


    /**
     * Writes text with the TSV control characters escaped.
     *
     * @param out the output writer
     * @param value the value
     * @throws IOException on output errors
     */
    private static void writeTsvValue(PrintWriter out, String value) throws IOException
    {
        for(char val : value.toCharArray())
        {
            if(val == '\\')
                out.print("\\\\");
            else if(val == '\t')
                out.print("\\t");
            else if(val == '\r')
                out.print("\\r");
            else if(val == '\n')
                out.print("\\n");
            else
                out.print(val);
        }
    }


    /**
     * Writes the text of an IRI as the RDF languages and the TSV results write it between angle brackets. The
     * characters that their {@code IRIREF} production excludes (the control characters, the space, the backslash and
     * {@code <>"{}|^`}) are written by numeric escapes, the only escapes an IRI may hold, so that a parser reads the
     * text of the IRI back, although a text with such characters is no IRI.
     *
     * @param out the output writer
     * @param value the value
     * @throws IOException on output errors
     */
    private static void writeTsvIriValue(PrintWriter out, String value) throws IOException
    {
        for(char val : value.toCharArray())
        {
            if(val <= ' ' || "<>\"{}|^`\\".indexOf(val) >= 0)
                out.printf("\\u%04X", (int) val);
            else
                out.print(val);
        }
    }


    /**
     * Writes a literal lexical form as a quoted TSV field with escapes.
     *
     * @param out the output writer
     * @param value the value
     * @throws IOException on output errors
     */
    private static void writeTsvLiteralValue(PrintWriter out, String value) throws IOException
    {
        for(char val : value.toCharArray())
        {
            if(val == '\\')
                out.print("\\\\");
            else if(val == '\t')
                out.print("\\t");
            else if(val == '\r')
                out.print("\\r");
            else if(val == '\n')
                out.print("\\n");
            else if(val == '"')
                out.print("\\\"");
            else
                out.print(val);
        }
    }


    /**
     * Writes text as a quoted CSV field when it contains special characters.
     *
     * @param out the output writer
     * @param value the value
     * @throws IOException on output errors
     */
    private static void writeCsvValue(PrintWriter out, String value) throws IOException
    {
        writeCsvValue(out, value, 1);
    }


    /**
     * Writes text as a CSV field nested in {@code multiplicity} quoted fields (see {@link #writeCsvTripleTerm}), quoted
     * when it contains special characters.
     *
     * @param out the output writer
     * @param value the value
     * @param multiplicity number of quotation marks denoting one quotation mark at this level of nesting
     * @throws IOException on output errors
     */
    private static void writeCsvValue(PrintWriter out, String value, int multiplicity) throws IOException
    {
        if(requiresCsvQuoting(value))
            writeCsvQuotedValue(out, value, multiplicity);
        else
            out.print(value);
    }


    /**
     * Writes text as a quoted CSV field nested in {@code multiplicity} quoted fields (see {@link #writeCsvTripleTerm}):
     * the enclosing quotation marks are written {@code multiplicity} times and the inner ones twice as many times.
     *
     * @param out the output writer
     * @param value the value
     * @param multiplicity number of quotation marks denoting one quotation mark at this level of nesting
     * @throws IOException on output errors
     */
    private static void writeCsvQuotedValue(PrintWriter out, String value, int multiplicity) throws IOException
    {
        writeCsvQuotationMark(out, multiplicity);

        for(char val : value.toCharArray())
        {
            if(val == '"')
                writeCsvQuotationMark(out, 2 * multiplicity);
            else
                out.print(val);
        }

        writeCsvQuotationMark(out, multiplicity);
    }


    /**
     * Writes the given number of quotation marks.
     *
     * @param out the output writer
     * @param count the number of quotation marks
     * @throws IOException on output errors
     */
    private static void writeCsvQuotationMark(PrintWriter out, int count) throws IOException
    {
        for(int i = 0; i < count; i++)
            out.print('"');
    }


    /**
     * True if text written as a CSV field has to be quoted: it contains a quotation mark, a comma or a line break.
     *
     * @param value the value
     * @return true if text written as a CSV field has to be quoted, false otherwise
     */
    private static boolean requiresCsvQuoting(String value)
    {
        for(char val : value.toCharArray())
            if(val == '"' || val == ',' || val == '\n' || val == '\r')
                return true;

        return false;
    }
}
