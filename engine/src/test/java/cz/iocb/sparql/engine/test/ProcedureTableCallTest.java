package cz.iocb.sparql.engine.test;

import static cz.iocb.sparql.engine.mapping.classes.BuiltinClasses.xsdString;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import cz.iocb.sparql.engine.config.SparqlDatabaseConfiguration;
import cz.iocb.sparql.engine.database.DatabaseSchema;
import cz.iocb.sparql.engine.database.DatabaseTable;
import cz.iocb.sparql.engine.database.Function;
import cz.iocb.sparql.engine.imcode.SqlSelect;
import cz.iocb.sparql.engine.mapping.classes.StringUserIriClass;
import cz.iocb.sparql.engine.mapping.extension.ParameterDefinition;
import cz.iocb.sparql.engine.mapping.extension.ProcedureDefinition;
import cz.iocb.sparql.engine.mapping.extension.ResultDefinition;
import cz.iocb.sparql.engine.rdf.Iri;
import cz.iocb.sparql.engine.rdf.RdfTerm;
import cz.iocb.sparql.engine.request.Engine;
import cz.iocb.sparql.engine.request.Request;
import cz.iocb.sparql.engine.request.Request.PreparedQuery;
import cz.iocb.sparql.engine.request.Result;
import cz.iocb.sparql.engine.translator.TranslateVisitor;
import cz.iocb.sparql.testing.Database;



/**
 * The function of a deterministic procedure is called as a table of the statement, joined laterally with the solutions
 * that the call takes its values from, so that the database takes the query of an SQL function for a part of the
 * statement and plans it with the rest; the function of a procedure that is not deterministic is called in the list of
 * the outputs.
 *
 * The things {@code a} and {@code b} have the tag {@code red}, {@code c} the tag {@code blue}. The procedures
 * {@code ex:tagged} and {@code ex:drawn} (declared not deterministic) call an SQL function returning the rows of the
 * things of a tag, {@code ex:named} one returning their names alone.
 */
public class ProcedureTableCallTest
{
    /**
     * Prefix declarations prepended to every query.
     */
    private static final String prefix = "PREFIX ex: <http://example.org/> ";

    /**
     * Configuration mapping the table and the procedures.
     */
    private static SparqlDatabaseConfiguration config = null;


    /**
     * Creates the {@code procedure_table_call_test} schema with the table and the functions, and maps them.
     *
     * @throws SQLException on database errors
     */
    @BeforeAll
    static void init() throws SQLException
    {
        DataSource connectionPool = Database.getPool();

        try(Connection connection = connectionPool.getConnection(); Statement statement = connection.createStatement())
        {
            statement.execute("create schema procedure_table_call_test");
            statement.execute(
                    "create table procedure_table_call_test.item (x varchar primary key, tag varchar not null)");
            statement.execute("insert into procedure_table_call_test.item values ('a', 'red'), ('b', 'red'), "
                    + "('c', 'blue')");
            statement.execute("""
                    create function procedure_table_call_test.tagged(tag varchar) \
                    returns table (thing varchar, length int4) language sql stable as \
                    $$ select x, length(x) from procedure_table_call_test.item where item.tag = $1 $$""");
            statement.execute("""
                    create function procedure_table_call_test.named(tag varchar) returns setof varchar \
                    language sql stable as $$ select x from procedure_table_call_test.item where item.tag = $1 $$""");
        }

        DatabaseSchema schema = new DatabaseSchema(connectionPool);

        config = new SparqlDatabaseConfiguration(null, connectionPool, schema, true);
        config.addPrefix("ex", "http://example.org/");

        StringUserIriClass thing = new StringUserIriClass("thing", "http://example.org/thing/", "[a-z]");
        config.addIriClass(thing);

        DatabaseTable item = new DatabaseTable("procedure_table_call_test", "item");

        config.addQuadMapping(item, null, config.createIriMapping("thing", "x"), config.createIriMapping("ex:tag"),
                config.createLiteralMapping(xsdString, "tag"));

        for(String name : List.of("tagged", "drawn"))
        {
            ProcedureDefinition procedure = new ProcedureDefinition("http://example.org/" + name,
                    new Function("procedure_table_call_test", "tagged"));
            procedure.addParameter(new ParameterDefinition("http://example.org/of", xsdString, null));
            procedure.addResult(new ResultDefinition(null, thing, "thing"));
            procedure.setDeterministic(name.equals("tagged"));
            config.addProcedure(procedure);
        }

        ProcedureDefinition named = new ProcedureDefinition("http://example.org/named",
                new Function("procedure_table_call_test", "named"));
        named.addParameter(new ParameterDefinition("http://example.org/of", xsdString, null));
        named.addResult(new ResultDefinition(thing));
        config.addProcedure(named);
    }


    /**
     * The values of the first variable of the rows of a query.
     *
     * @param query the query, without the prefix declarations
     * @return the values of the first variable of the rows of the query
     * @throws Exception on errors
     */
    private static List<RdfTerm> execute(String query) throws Exception
    {
        try(Request request = new Engine(config).getRequest(); Result result = request.execute(prefix + query))
        {
            List<RdfTerm> rows = new ArrayList<>();

            while(result.next())
                rows.add(result.get(0));

            return rows;
        }
    }


    /**
     * The IRI of a thing.
     *
     * @param name the name of the thing
     * @return the IRI of the thing
     */
    private static RdfTerm thing(String name)
    {
        return new Iri("http://example.org/thing/" + name);
    }


    /**
     * The SQL code that a query is translated to.
     *
     * @param query the query, without the prefix declarations
     * @return the SQL code that the query is translated to
     * @throws Exception on errors
     */
    private static String translate(String query) throws Exception
    {
        try(Request request = new Engine(config).getRequest())
        {
            PreparedQuery prepared = request.prepareQuery(prefix + query, null);
            SqlSelect imcode = new TranslateVisitor(request).translate(prepared.getSyntaxTree(), null, null, List.of());

            return imcode.optimize(request, false).optimize(request, true).translate(request);
        }
    }


    /**
     * The plan that the database makes for the SQL code of a query.
     *
     * @param query the query, without the prefix declarations
     * @return the plan that the database makes for the SQL code of the query
     * @throws Exception on errors
     */
    private static String explain(String query) throws Exception
    {
        try(Connection connection = Database.getPool().getConnection();
                Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery("explain (costs off) " + translate(query)))
        {
            StringBuilder plan = new StringBuilder();

            while(result.next())
                plan.append(result.getString(1)).append('\n');

            return plan.toString();
        }
    }


    @Test
    @DisplayName("a call taking no value of the solutions is a table of the statement")
    void independentCall() throws Exception
    {
        String query = "SELECT ?x WHERE { ?x ex:tagged [ ex:of 'red' ] }";

        assertThat(execute(query), containsInAnyOrder(thing("a"), thing("b")));
        assertThat(translate(query), containsString("FROM \"procedure_table_call_test\".\"tagged\"("));

        // the database takes the query of the function for a part of the statement
        assertThat(explain(query), not(containsString("Function Scan")));
        assertThat(explain(query), not(containsString("ProjectSet")));
        assertThat(explain(query), containsString("item"));
    }


    @Test
    @DisplayName("a call taking a value of the solutions is joined with them laterally")
    void dependentCall() throws Exception
    {
        String query = "SELECT ?y WHERE { ?x ex:tag ?t . ?y ex:tagged [ ex:of ?t ] }";

        assertThat(execute(query),
                containsInAnyOrder(thing("a"), thing("b"), thing("a"), thing("b"), thing("c")));
        assertThat(translate(query), containsString("CROSS JOIN LATERAL \"procedure_table_call_test\".\"tagged\"("));
        assertThat(explain(query), not(containsString("Function Scan")));
    }


    @Test
    @DisplayName("a function returning values is called as a table of one column")
    void valueFunction() throws Exception
    {
        assertThat(execute("SELECT ?x WHERE { ?x ex:named [ ex:of 'red' ] }"),
                containsInAnyOrder(thing("a"), thing("b")));
        assertThat(execute("SELECT ?y WHERE { ?x ex:tag ?t . ?y ex:named [ ex:of ?t ] FILTER(?x != ?y) }"),
                containsInAnyOrder(thing("a"), thing("b")));
        assertThat(explain("SELECT ?x WHERE { ?x ex:named [ ex:of 'red' ] }"), not(containsString("Function Scan")));
    }


    @Test
    @DisplayName("a procedure that is not deterministic is called in the list of the outputs")
    void notDeterministic() throws Exception
    {
        String query = "SELECT ?y WHERE { ?x ex:tag ?t . ?y ex:drawn [ ex:of ?t ] }";

        assertThat(execute(query),
                containsInAnyOrder(thing("a"), thing("b"), thing("a"), thing("b"), thing("c")));
        assertThat(translate(query), containsString("SELECT \"procedure_table_call_test\".\"tagged\"("));
        assertThat(translate(query), not(containsString("LATERAL")));
    }
}
