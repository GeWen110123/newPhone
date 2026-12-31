package com.phone.module.service.export;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import javax.sql.DataSource;
import java.sql.*;
import java.util.*;
import java.util.function.Consumer;

/** Forward-only streaming keeps a full export independent of page sizes and heap-sized result lists. */
@Component
public class ExportSourceReader {
    private final JdbcTemplate jdbc;
    private volatile String binaryCast;
    public ExportSourceReader(DataSource source){jdbc=new JdbcTemplate(source);}
    public String sameIdentifier(String first,String second) {
        if(binaryCast==null)binaryCast=jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<String>)connection->
                "MySQL".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName())?"binary":"varbinary");
        return "cast("+first+" as "+binaryCast+")=cast("+second+" as "+binaryCast+")";
    }
    public record Filter(String sql,List<Object> args) {
        public static Filter of(String sql,Object... args){return new Filter(sql,Arrays.asList(args));}
        public Filter or(Filter other){var values=new ArrayList<>(args);values.addAll(other.args);return new Filter("("+sql+") or ("+other.sql+")",values);}
        public Filter and(Filter other){var values=new ArrayList<>(args);values.addAll(other.args);return new Filter("("+sql+") and ("+other.sql+")",values);}
    }
    public static Filter ids(String column,Collection<String> ids) {
        if(ids.isEmpty())return Filter.of("1=0");
        return new Filter(column+" in ("+String.join(",",Collections.nCopies(ids.size(),"?"))+")",new ArrayList<>(ids));
    }
    public void read(String table,String alias,Filter filter,Consumer<Map<String,Object>> sink) {
        if(!Set.of("account","video","address_video","comment","account_content","address_account_content","account_follow_user","account_fans_user","account_ip","ai_persona_profile").contains(table))throw new IllegalArgumentException("Invalid export source");
        jdbc.query(connection->{
            var statement=connection.prepareStatement("select "+alias+".* from "+table+" "+alias+" where "+filter.sql,ResultSet.TYPE_FORWARD_ONLY,ResultSet.CONCUR_READ_ONLY);
            // MySQL's streaming mode does not require changing the application's JDBC URL.
            statement.setFetchSize("MySQL".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName())?Integer.MIN_VALUE:256);
            for(int index=0;index<filter.args.size();index++)statement.setObject(index+1,filter.args.get(index));
            return statement;
        },(org.springframework.jdbc.core.RowCallbackHandler)result->{
            var row=new LinkedHashMap<String,Object>();var fields=result.getMetaData();
            for(int index=1;index<=fields.getColumnCount();index++){
                Object value=result.getObject(index);
                if(value instanceof Timestamp timestamp)value=timestamp.toInstant().toString();
                else if(value instanceof Clob text)value=text.getSubString(1,Math.toIntExact(text.length()));
                row.put(fields.getColumnLabel(index).toLowerCase(Locale.ROOT),value);
            }
            sink.accept(row);
        });
    }
}
