package local.maimap.review;

import java.lang.instrument.*;
import java.security.ProtectionDomain;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

public final class ReplayAgent {
    public static void premain(String unused, Instrumentation instrumentation) {
        instrumentation.addTransformer(new ClassFileTransformer() {
            public byte[] transform(ClassLoader loader, String name, Class<?> old, ProtectionDomain domain, byte[] bytes) {
                // Instrument interleaved buffer draws only in the private renderer.
                if(loader!=null&&loader.getClass().getName().endsWith("LaunchClassLoader")&&name!=null&&
                   !name.startsWith("local/maimap/")&&!name.startsWith("org/lwjgl/")&&
                   new String(bytes,java.nio.charset.StandardCharsets.ISO_8859_1).contains("glDrawArrays")){
                    ClassNode node=new ClassNode();new ClassReader(bytes).accept(node,0);
                    int replaced=0;
                    for(MethodNode m:node.methods){
                        boolean vertex=false,uv=false;
                        for(AbstractInsnNode i:m.instructions.toArray())if(i instanceof MethodInsnNode){
                            MethodInsnNode c=(MethodInsnNode)i;
                            if(!c.owner.equals("org/lwjgl/opengl/GL11"))continue;
                            if(c.name.equals("glVertexPointer")&&c.desc.equals("(IIIJ)V"))vertex=true;
                            if(c.name.equals("glTexCoordPointer")&&c.desc.equals("(IIIJ)V"))uv=true;
                        }
                        if(!vertex||!uv)continue;
                        for(AbstractInsnNode i:m.instructions.toArray())if(i instanceof MethodInsnNode){
                            MethodInsnNode c=(MethodInsnNode)i;
                            if(c.owner.equals("org/lwjgl/opengl/GL11")&&(
                               (c.desc.equals("(IIIJ)V")&&(c.name.equals("glVertexPointer")||c.name.equals("glTexCoordPointer")||c.name.equals("glColorPointer")))||
                               (c.name.equals("glDrawArrays")&&c.desc.equals("(III)V")))){
                                c.owner="local/maimap/BufferReplay";replaced++;
                            }
                        }
                    }
                    if(replaced>0){
                        ClassWriter w=new ClassWriter(0);node.accept(w);return w.toByteArray();
                    }
                }
                if("net/minecraft/client/model/ModelRenderer".equals(name)||"brs".equals(name)){
                    ClassNode n=new ClassNode();new ClassReader(bytes).accept(n,0);
                    String helper="local/maimap/SavedReplay";
                    int calls=0;
                    for(MethodNode m:n.methods)if(m.desc.equals("(F)V")){
                        for(AbstractInsnNode i:m.instructions.toArray()){
                            if(i instanceof FieldInsnNode&&i.getOpcode()==Opcodes.GETFIELD){
                                FieldInsnNode f=(FieldInsnNode)i;
                                if(f.desc.equals("Z")&&(f.name.equals("field_78812_q")||f.name.equals("compiled")||f.name.equals("t")))
                                    m.instructions.insert(f,new MethodInsnNode(Opcodes.INVOKESTATIC,helper,"compiled","(Z)Z",false));
                            }
                            if(i instanceof MethodInsnNode){
                                MethodInsnNode call=(MethodInsnNode)i;
                                if(!call.desc.equals("(I)V")||!(call.name.equals("func_179148_o")||call.name.equals("callList")||call.owner.equals("bus")&&call.name.equals("s")))continue;
                                m.instructions.insertBefore(i,new VarInsnNode(Opcodes.ALOAD,0));
                                m.instructions.insertBefore(i,new VarInsnNode(Opcodes.FLOAD,1));
                                call.owner=helper;call.name="draw";call.desc="(ILjava/lang/Object;F)V";calls++;
                            }
                        }
                        m.maxStack+=2;
                    }
                    System.out.println("[MaiMap review] ModelRenderer draw calls "+calls);
                    ClassWriter w=new ClassWriter(0);n.accept(w);return w.toByteArray();
                }
                return null;
            }
        });
    }
}
