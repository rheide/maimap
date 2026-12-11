package local.maimap.review;

// Test-client-only camera projection. The Minecraft block renderers remain in charge of every pixel.
import java.lang.instrument.*;
import java.security.ProtectionDomain;
import org.lwjgl.opengl.GL11;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

public final class OrthoFixture {
    public static void premain(String unused, Instrumentation instrumentation) {
        instrumentation.addTransformer(new ClassFileTransformer() {
            public byte[] transform(ClassLoader loader, String name, Class<?> old, ProtectionDomain domain, byte[] bytes) {
                if (!"net/minecraft/client/renderer/EntityRenderer".equals(name) && !"buq".equals(name)) return null;
                ClassNode node=new ClassNode();
                new ClassReader(bytes).accept(node,0);
                int count=0;
                for(MethodNode method:node.methods){
                    // The world pass rebuilds the projection for sky and terrain after camera setup.
                    for(AbstractInsnNode ins:method.instructions.toArray()){
                        if(!(ins instanceof MethodInsnNode))continue;
                        MethodInsnNode call=(MethodInsnNode)ins;
                        if(call.owner.equals("org/lwjgl/util/glu/Project")&&call.name.equals("gluPerspective")){
                            call.owner="local/maimap/review/OrthoFixture";call.name="project";count++;
                        }
                    }
                }
                System.out.println("[Maimap review] Orthographic camera calls: "+count);
                ClassWriter out=new ClassWriter(0);node.accept(out);return out.toByteArray();
            }
        });
    }
    public static void project(float fov,float aspect,float near,float far){
        double half=Double.parseDouble(System.getProperty("maimap.span","40"))/2;
        GL11.glOrtho(-half*aspect,half*aspect,-half,half,near,far);
    }
}
