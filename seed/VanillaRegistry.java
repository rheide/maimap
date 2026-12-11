package local.maimap.seed;

import java.io.PrintWriter;
import java.lang.reflect.Method;

public final class VanillaRegistry {
    public static void main(String[] args) throws Exception {
        Class.forName("ni").getMethod("c").invoke(null);
        Class<?> block=Class.forName("aow");
        Object registry=block.getField("h").get(null);
        Method name=Class.forName("fh").getMethod("b",Object.class);
        Method id=block.getMethod("a",block);
        try(PrintWriter out=new PrintWriter(args[0],"UTF-8")){
            for(Object value:(Iterable<?>)registry)
                out.println(id.invoke(null,value)+"\t"+name.invoke(registry,value));
        }
    }
}
