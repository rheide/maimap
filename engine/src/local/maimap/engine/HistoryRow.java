package local.maimap.engine;

import com.google.gson.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.sql.*;
import java.util.zip.*;
import static local.maimap.engine.IO.*;

/** Compact descriptors, with independently readable bounds for the camera index. */
final class HistoryRow {
    private static final byte[] DICT=bytes("{\"x\":,\"z\":,\"width\":128,\"depth\":128,\"ymin\":,\"ymax\":,\"columns\":16384,\"palette\":[0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19,20,21,22,23,24,25,26,27,28,29,30,31,32],\"files\":{\"1\":\"lod-1-.bin.gz\",\"2\":\"lod-2-.bin.gz\",\"4\":\"lod-4-.bin.gz\",\"8\":\"lod-8-.bin.gz\",\"16\":\"lod-16-.bin.gz\",\"structure\":\"structure-.bin.gz\"},\"liveVersion\":\"\"}");
    static byte[] encode(String json)throws IOException{
        Deflater def=new Deflater(2,true);
        try{
            def.setDictionary(DICT);
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            out.write(1);
            try(DeflaterOutputStream zip=new DeflaterOutputStream(out,def)){zip.write(bytes(json));}
            return out.toByteArray();
        }finally{def.end();}
    }
    static String decode(byte[] body)throws IOException{
        if(body[0]=='{')return text(body);
        if(body[0]!=1)throw new IOException("Unknown timeline encoding");
        Inflater inf=new Inflater(true);
        try{
            inf.setDictionary(DICT);
            return text(read(new InflaterInputStream(new ByteArrayInputStream(body,1,body.length-1),inf)));
        }finally{inf.end();}
    }
    static final String INSERT="INSERT INTO versions(k,since,until,body,region,bounds) VALUES(?,?,?,?,?,?)";
    static void insert(PreparedStatement p,String key,String since,String until,String body,JsonObject t)throws SQLException,IOException{
        p.setString(1,key);p.setString(2,since);p.setString(3,until);p.setBytes(4,encode(body));
        if(key.startsWith("0:")){
            int x=num(t,"x"),z=num(t,"z");
            p.setLong(5,ArchiveUpdates.key(x>>9,z>>9));
            ByteBuffer box=buffer(24);
            for(String field:LiveIndex.BOUNDS)box.putInt(t.has(field)?num(t,field):0);
            p.setBytes(6,box.array());
        }else{p.setNull(5,Types.INTEGER);p.setNull(6,Types.BLOB);}
        p.executeUpdate();
    }
    static boolean modern(Connection c)throws SQLException{
        try(Statement s=c.createStatement();ResultSet r=s.executeQuery("PRAGMA user_version")){return r.next()&&r.getInt(1)==1;}
    }
    static void prepare(Connection c,java.nio.file.Path site)throws SQLException,IOException{
        if(modern(c))return;
        try(Statement s=c.createStatement();ResultSet r=s.executeQuery("PRAGMA user_version")){
            if(!r.next()||r.getInt(1)!=0)throw new IOException("Unknown timeline database version");
        }
        try(Statement s=c.createStatement()){
            boolean migrate;
            try(ResultSet r=s.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='versions'")){migrate=r.next();}
            c.setAutoCommit(false);
            try{
                HistoryDetail.schema(s);
                if(migrate)s.execute("ALTER TABLE versions RENAME TO prior");
                s.execute("CREATE TABLE versions(k TEXT,since TEXT,until TEXT,body BLOB NOT NULL,region INTEGER,bounds BLOB,PRIMARY KEY(k,since))");
                if(migrate){
                    try(PreparedStatement insert=c.prepareStatement(INSERT);
                        Statement scan=c.createStatement();ResultSet r=scan.executeQuery("SELECT k,since,until,body FROM prior ORDER BY k,since")){
                        String last=null;
                        JsonObject previous=null;
                        while(r.next()){
                            String body=r.getString(4);
                            String key=r.getString(1),since=r.getString(2);
                            JsonObject tile=parse(body);
                            insert(insert,key,since,r.getString(3),body,tile);
                            if(key.startsWith("0:")&&key.equals(last))HistoryDetail.record(c,site,key,since,previous,tile);
                            previous=tile;last=key;
                        }
                    }
                    s.execute("DROP TABLE prior");
                }
                s.execute("CREATE UNIQUE INDEX active ON versions(k) WHERE until IS NULL");
                s.execute("CREATE INDEX by_region ON versions(region) WHERE region IS NOT NULL");
                s.execute("PRAGMA user_version=1");
                c.commit();
            }finally{c.rollback();c.setAutoCommit(true);}
            if(migrate)s.execute("VACUUM");
        }
    }
}
