package cz.iocb.sparql.engine.test;

import static cz.iocb.sparql.engine.config.SparqlDatabaseConfiguration.getColumns;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import cz.iocb.sparql.engine.config.SparqlDatabaseConfiguration;
import cz.iocb.sparql.engine.database.Column;
import cz.iocb.sparql.engine.database.DatabaseSchema;
import cz.iocb.sparql.engine.database.Function;
import cz.iocb.sparql.engine.database.SqlType;
import cz.iocb.sparql.engine.imcode.SqlSelect;
import cz.iocb.sparql.engine.mapping.classes.IntegerUserIriClass;
import cz.iocb.sparql.engine.mapping.classes.ResourceClass;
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
 * Two sides that bind a variable in the same several classes, held in columns of the same types, are compared by a key
 * of the classes, the number of the class that has a value and its columns, and not by the alternatives of the
 * comparisons of the classes, so that the database can hash the sides: a join, an OPTIONAL, a MINUS and an EXISTS
 * test.
 *
 * The procedure {@code ex:tagged} gives the items of a tag, which are things or others, both numbered. The tag
 * {@code red} has the things 1, 2 and 5 and the other 1, the tag {@code blue} the thing 2, the other 1 twice and the
 * others 3 and 5: the thing 5 and the other 5 have the same number, but are different items. The procedure
 * {@code ex:named} gives the same items and those with a name instead of a number, whose class is held in a column of
 * another type, so that no key compares its classes.
 */
public class ClassKeyJoinTest
{
    /**
     * Prefix declarations prepended to every query.
     */
    private static final String prefix = "PREFIX ex: <http://example.org/> ";

    /**
     * Configuration mapping the procedures.
     */
    private static SparqlDatabaseConfiguration config = null;


    /**
     * Creates the {@code class_key_join_test} schema with the table of the items and the functions, and maps them.
     *
     * @throws SQLException on database errors
     */
    @BeforeAll
    static void init() throws SQLException
    {
        DataSource connectionPool = Database.getPool();

        try(Connection connection = connectionPool.getConnection(); Statement statement = connection.createStatement())
        {
            statement.execute("create schema class_key_join_test");
            statement.execute("create table class_key_join_test.item (kind varchar not null, id int4, name varchar, "
                    + "tag varchar not null)");
            statement.execute("insert into class_key_join_test.item values ('thing', 1, null, 'red'), "
                    + "('thing', 2, null, 'red'), ('thing', 5, null, 'red'), ('other', 1, null, 'red'), "
                    + "('named', null, 'a', 'red'), ('thing', 2, null, 'blue'), ('other', 1, null, 'blue'), "
                    + "('other', 1, null, 'blue'), ('other', 3, null, 'blue'), ('other', 5, null, 'blue'), "
                    + "('named', null, 'a', 'blue'), ('named', null, 'b', 'blue')");
            statement.execute("""
                    create function class_key_join_test.tagged(tag varchar) \
                    returns table (thing int4, other int4) language sql stable as $$ \
                    select case when kind = 'thing' then id end, case when kind = 'other' then id end \
                    from class_key_join_test.item where item.tag = $1 and kind <> 'named' $$""");
            statement.execute("""
                    create function class_key_join_test.named(tag varchar) \
                    returns table (thing int4, other int4, named varchar) language sql stable as $$ \
                    select case when kind = 'thing' then id end, case when kind = 'other' then id end, name \
                    from class_key_join_test.item where item.tag = $1 $$""");
        }

        DatabaseSchema schema = new DatabaseSchema(connectionPool);

        config = new SparqlDatabaseConfiguration(null, connectionPool, schema, true);
        config.addPrefix("ex", "http://example.org/");

        IntegerUserIriClass thing = new IntegerUserIriClass("thing", SqlType.of("integer"), "http://example.org/thing/",
                "");
        IntegerUserIriClass other = new IntegerUserIriClass("other", SqlType.of("integer"), "http://example.org/other/",
                "");
        StringUserIriClass named = new StringUserIriClass("named", "http://example.org/named/", "[a-z]");
        config.addIriClass(thing);
        config.addIriClass(other);
        config.addIriClass(named);

        Map<ResourceClass, List<Column>> numbered = new HashMap<>();
        numbered.put(thing, getColumns(thing, "thing"));
        numbered.put(other, getColumns(other, "other"));

        ProcedureDefinition tagged = new ProcedureDefinition("http://example.org/tagged",
                new Function("class_key_join_test", "tagged"));
        tagged.addParameter(new ParameterDefinition("http://example.org/of", xsdString, null));
        tagged.addResult(new ResultDefinition(null, numbered));
        config.addProcedure(tagged);

        Map<ResourceClass, List<Column>> all = new HashMap<>(numbered);
        all.put(named, getColumns(named, "named"));

        ProcedureDefinition namedItems = new ProcedureDefinition("http://example.org/named",
                new Function("class_key_join_test", "named"));
        namedItems.addParameter(new ParameterDefinition("http://example.org/of", xsdString, null));
        namedItems.addResult(new ResultDefinition(null, all));
        config.addProcedure(namedItems);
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
     * @param number the number of the thing
     * @return the IRI of the thing
     */
    private static RdfTerm thing(int number)
    {
        return new Iri("http://example.org/thing/" + number);
    }


    /**
     * The IRI of an other.
     *
     * @param number the number of the other
     * @return the IRI of the other
     */
    private static RdfTerm other(int number)
    {
        return new Iri("http://example.org/other/" + number);
    }


    /**
     * The IRI of a named item.
     *
     * @param name the name of the item
     * @return the IRI of the named item
     */
    private static RdfTerm named(String name)
    {
        return new Iri("http://example.org/named/" + name);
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
     * The plan that the database makes for the SQL code of a query when it may join two tables by a nested loop only
     * where it has no other way, which it has when it can hash or merge them by their condition.
     *
     * @param query the query, without the prefix declarations
     * @return the plan that the database makes for the SQL code of the query
     * @throws Exception on errors
     */
    private static String explain(String query) throws Exception
    {
        String sql = translate(query);

        try(Connection connection = Database.getPool().getConnection())
        {
            connection.setAutoCommit(false);

            try(Statement statement = connection.createStatement())
            {
                statement.execute("set local enable_nestloop = off");

                try(ResultSet result = statement.executeQuery("explain (costs off) " + sql))
                {
                    StringBuilder plan = new StringBuilder();

                    while(result.next())
                        plan.append(result.getString(1)).append('\n');

                    return plan.toString();
                }
            }
            finally
            {
                connection.rollback();
                connection.setAutoCommit(true);
            }
        }
    }


    @Test
    @DisplayName("a join compares a variable of several classes by their key")
    void join() throws Exception
    {
        String query = "SELECT ?x WHERE { ?x ex:tagged [ ex:of 'red' ] . ?x ex:tagged [ ex:of 'blue' ] }";

        // the thing 5 and the other 5 are different items
        assertThat(execute(query), containsInAnyOrder(thing(2), other(1), other(1)));
        assertThat(translate(query), not(containsString(" OR ")));
        assertThat(explain(query), not(containsString("Nested Loop")));
    }


    @Test
    @DisplayName("an OPTIONAL compares a variable of several classes by their key")
    void optional() throws Exception
    {
        String query = "SELECT ?x WHERE { ?x ex:tagged [ ex:of 'red' ] OPTIONAL { ?x ex:tagged [ ex:of 'blue' ] } }";

        assertThat(execute(query), containsInAnyOrder(thing(1), thing(2), thing(5), other(1), other(1)));
        assertThat(translate(query), not(containsString(" OR ")));
        assertThat(explain(query), not(containsString("Nested Loop")));
    }


    @Test
    @DisplayName("a MINUS compares a variable of several classes by their key")
    void minus() throws Exception
    {
        String query = "SELECT ?x WHERE { ?x ex:tagged [ ex:of 'red' ] MINUS { ?x ex:tagged [ ex:of 'blue' ] } }";

        assertThat(execute(query), containsInAnyOrder(thing(1), thing(5)));
        assertThat(translate(query), not(containsString(" OR ")));
        assertThat(explain(query), not(containsString("Nested Loop")));
    }


    @Test
    @DisplayName("an EXISTS test compares a variable of several classes by their key")
    void exists() throws Exception
    {
        String query = "SELECT ?x WHERE { ?x ex:tagged [ ex:of 'blue' ] "
                + "FILTER NOT EXISTS { ?x ex:tagged [ ex:of 'red' ] } }";

        assertThat(execute(query), containsInAnyOrder(other(3), other(5)));
        assertThat(translate(query), not(containsString(" OR ")));
        assertThat(explain(query), not(containsString("Nested Loop")));
    }


    @Test
    @DisplayName("classes held in columns of different types are compared one by one")
    void differentTypes() throws Exception
    {
        String query = "SELECT ?x WHERE { ?x ex:named [ ex:of 'red' ] . ?x ex:named [ ex:of 'blue' ] }";

        assertThat(execute(query), containsInAnyOrder(thing(2), other(1), other(1), named("a")));
        assertThat(translate(query), containsString(" OR "));
    }


    @Test
    @DisplayName("a side of fewer classes is compared in its classes alone")
    void fewerClasses() throws Exception
    {
        String query = "SELECT ?x WHERE { ?x ex:tagged [ ex:of 'red' ] . ?x ex:named [ ex:of 'blue' ] }";

        assertThat(execute(query), containsInAnyOrder(thing(2), other(1), other(1)));
        assertThat(translate(query), not(containsString(" OR ")));
        assertThat(explain(query), not(containsString("Nested Loop")));
    }
}
