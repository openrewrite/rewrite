/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.java.lombok;

/**
 * The source of a javac {@link com.sun.source.util.Plugin} that {@link LombokEmulationAssertions} compiles with the
 * javac of the JDK running the tests and starts in the javac it forks.
 * <p>
 * Started as {@code -Xplugin:"LombokDump <out> [emulate]"}, it dumps every class the compiled sources declare, with
 * its members as javac's symbols hold them, and the symbol each reference in a method body resolves to, as soon as
 * javac has attributed and flow-analyzed a compilation unit. It writes the dump to {@code <out>.types} and the
 * errors javac reports, one per line as {@code File.java:line: message}, to {@code <out>.errors}. With
 * {@code emulate} it first registers rewrite's emulation of Lombok on javac's context, which it finds on the
 * processor path beside the plugin.
 * <p>
 * The source compiles on JDK 8 and every later JDK, against whichever javac runs it.
 */
final class JavacDumpPlugin {
    static final String CLASS_NAME = "lombokdump.LombokDumpPlugin";
    static final String NAME = "LombokDump";

    private JavacDumpPlugin() {
    }

    static final String SOURCE = """
      package lombokdump;

      import com.sun.source.tree.*;
      import com.sun.source.util.*;
      import com.sun.tools.javac.api.BasicJavacTask;
      import com.sun.tools.javac.api.DiagnosticFormatter;
      import com.sun.tools.javac.code.Symbol;
      import com.sun.tools.javac.tree.JCTree;
      import com.sun.tools.javac.tree.TreeInfo;
      import com.sun.tools.javac.util.Context;
      import com.sun.tools.javac.util.JCDiagnostic;
      import com.sun.tools.javac.util.Log;

      import javax.lang.model.element.*;
      import javax.lang.model.type.TypeKind;
      import javax.lang.model.type.TypeMirror;
      import javax.tools.Diagnostic;
      import javax.tools.JavaFileObject;
      import java.io.IOException;
      import java.nio.charset.StandardCharsets;
      import java.nio.file.Files;
      import java.nio.file.Paths;
      import java.util.*;
      import java.util.function.BiConsumer;

      public class LombokDumpPlugin implements Plugin {
          private final List<String> errors = new ArrayList<String>();
          private final Map<String, List<String>> dumps = new TreeMap<String, List<String>>();

          @Override
          public String getName() {
              return "LombokDump";
          }

          @Override
          public void init(JavacTask task, String... args) {
              final String out = args[0];
              final BasicJavacTask javacTask = (BasicJavacTask) task;
              if (args.length > 1 && "emulate".equals(args[1])) {
                  try {
                      Class<?> emulation = Class.forName("org.openrewrite.java.isolated.lombok.LombokEmulation", true,
                              LombokDumpPlugin.class.getClassLoader());
                      BiConsumer<Object, Throwable> onFailure = new BiConsumer<Object, Throwable>() {
                          @Override
                          public void accept(Object cu, Throwable t) {
                              synchronized (errors) {
                                  errors.add("emulation failed: " + stackTrace(t));
                              }
                          }
                      };
                      emulation.getMethod("onFailure", BiConsumer.class).invoke(null, onFailure);
                      emulation.getMethod("register", Context.class).invoke(null, javacTask.getContext());
                  } catch (Exception e) {
                      throw new IllegalStateException("Cannot register the emulation of Lombok", e);
                  }
              }
              task.addTaskListener(new TaskListener() {
                  @Override
                  public void started(TaskEvent e) {
                      captureErrors(javacTask.getContext());
                  }

                  @Override
                  public void finished(TaskEvent e) {
                      captureErrors(javacTask.getContext());
                      if (e.getKind() == TaskEvent.Kind.ANALYZE && e.getCompilationUnit() != null) {
                          String file = e.getCompilationUnit().getSourceFile().toUri().getPath();
                          if (!dumps.containsKey(file)) {
                              dumps.put(file, dump(e.getCompilationUnit()));
                          }
                      }
                  }
              });
              Runtime.getRuntime().addShutdownHook(new Thread() {
                  @Override
                  public void run() {
                      List<String> types = new ArrayList<String>();
                      for (Map.Entry<String, List<String>> dump : dumps.entrySet()) {
                          types.addAll(dump.getValue());
                      }
                      List<String> sorted;
                      synchronized (errors) {
                          sorted = new ArrayList<String>(errors);
                      }
                      Collections.sort(sorted);
                      try {
                          Files.write(Paths.get(out + ".types"), types, StandardCharsets.UTF_8);
                          Files.write(Paths.get(out + ".errors"), sorted, StandardCharsets.UTF_8);
                      } catch (IOException ex) {
                          throw new RuntimeException(ex);
                      }
                  }
              });
          }

          /**
           * Every diagnostic javac prints passes its log's formatter, which javac replaces when it makes a compiler
           * for a context, so wrap whatever formatter the current context's log has.
           */
          private void captureErrors(Context context) {
              Log log = Log.instance(context);
              final DiagnosticFormatter<JCDiagnostic> formatter = log.getDiagnosticFormatter();
              if (formatter instanceof Capturing) {
                  return;
              }
              log.setDiagnosticFormatter(new Capturing(formatter));
          }

          private class Capturing implements DiagnosticFormatter<JCDiagnostic> {
              private final DiagnosticFormatter<JCDiagnostic> delegate;

              Capturing(DiagnosticFormatter<JCDiagnostic> delegate) {
                  this.delegate = delegate;
              }

              @Override
              public boolean displaySource(JCDiagnostic diag) {
                  return delegate.displaySource(diag);
              }

              @Override
              public String format(JCDiagnostic diag, Locale l) {
                  if (diag.getKind() == Diagnostic.Kind.ERROR) {
                      JavaFileObject source = diag.getSource();
                      synchronized (errors) {
                          errors.add((source == null ? "?" : source.toUri().getPath()) + ":" + diag.getLineNumber() +
                                     ": " + diag.getMessage(Locale.ROOT));
                      }
                  }
                  return delegate.format(diag, l);
              }

              @Override
              public String formatMessage(JCDiagnostic diag, Locale l) {
                  return delegate.formatMessage(diag, l);
              }

              @Override
              public String formatKind(JCDiagnostic diag, Locale l) {
                  return delegate.formatKind(diag, l);
              }

              @Override
              public String formatSource(JCDiagnostic diag, boolean fullname, Locale l) {
                  return delegate.formatSource(diag, fullname, l);
              }

              @Override
              public String formatPosition(JCDiagnostic diag, PositionKind pk, Locale l) {
                  return delegate.formatPosition(diag, pk, l);
              }

              @Override
              public Configuration getConfiguration() {
                  return delegate.getConfiguration();
              }
          }

          private static String stackTrace(Throwable t) {
              java.io.StringWriter w = new java.io.StringWriter();
              t.printStackTrace(new java.io.PrintWriter(w));
              return w.toString();
          }

          private List<String> dump(CompilationUnitTree cu) {
              List<String> lines = new ArrayList<String>();
              Deque<TypeElement> types = new ArrayDeque<TypeElement>();
              for (Tree decl : cu.getTypeDecls()) {
                  if (decl instanceof JCTree.JCClassDecl && ((JCTree.JCClassDecl) decl).sym != null) {
                      types.add(((JCTree.JCClassDecl) decl).sym);
                  }
              }
              while (!types.isEmpty()) {
                  TypeElement type = types.poll();
                  List<TypeElement> nested = new ArrayList<TypeElement>();
                  StringBuilder line = new StringBuilder(kind(type)).append(' ').append(type.getQualifiedName())
                          .append(typeParameters(type.getTypeParameters())).append(modifiers(type));
                  if (type.getSuperclass().getKind() != TypeKind.NONE) {
                      line.append(" extends ").append(type.getSuperclass());
                  }
                  if (!type.getInterfaces().isEmpty()) {
                      line.append(" implements ").append(join(type.getInterfaces()));
                  }
                  lines.add(line.append(annotations(type)).toString());
                  for (Element member : type.getEnclosedElements()) {
                      lines.add("  " + member(member));
                      if (member instanceof TypeElement) {
                          nested.add((TypeElement) member);
                      }
                  }
                  for (int i = nested.size() - 1; i >= 0; i--) {
                      types.push(nested.get(i));
                  }
              }
              lines.add("references in " + cu.getSourceFile().getName().replace('\\\\', '/').replaceAll(".*/", ""));
              references(cu, lines);
              return lines;
          }

          private static String kind(Element e) {
              return e.getKind().name().toLowerCase(Locale.ROOT);
          }

          private static String member(Element member) {
              StringBuilder line = new StringBuilder(kind(member)).append(' ');
              if (member instanceof TypeElement) {
                  return line.append(((TypeElement) member).getQualifiedName()).toString();
              }
              if (member instanceof ExecutableElement) {
                  ExecutableElement method = (ExecutableElement) member;
                  line.append(typeParameters(method.getTypeParameters())).append(method.getSimpleName()).append('(');
                  for (int i = 0; i < method.getParameters().size(); i++) {
                      VariableElement param = method.getParameters().get(i);
                      // not its modifiers: Lombok makes the parameters it generates final, which nothing reads
                      line.append(i == 0 ? "" : ", ").append(param.getSimpleName()).append(": ").append(param.asType())
                              .append(annotations(param));
                  }
                  line.append(") : ").append(method.getReturnType());
                  if (!method.getThrownTypes().isEmpty()) {
                      line.append(" throws ").append(join(method.getThrownTypes()));
                  }
                  line.append(modifiers(member));
                  if (method.isVarArgs()) {
                      line.append(" varargs");
                  }
                  if (method.isDefault()) {
                      line.append(" default");
                  }
                  return line.append(annotations(member)).toString();
              }
              // not a constant's value: Lombok moves the initializers of some fields, which the emulation can't
              line.append(member.getSimpleName()).append(" : ").append(member.asType()).append(modifiers(member));
              return line.append(annotations(member)).toString();
          }

          private static String typeParameters(List<? extends TypeParameterElement> typeParameters) {
              if (typeParameters.isEmpty()) {
                  return "";
              }
              StringBuilder s = new StringBuilder("<");
              for (int i = 0; i < typeParameters.size(); i++) {
                  TypeParameterElement tp = typeParameters.get(i);
                  s.append(i == 0 ? "" : ", ").append(tp.getSimpleName()).append(" extends ").append(join(tp.getBounds()))
                          .append(annotations(tp));
              }
              return s.append("> ").toString();
          }

          private static String modifiers(Element e) {
              StringBuilder s = new StringBuilder();
              for (Modifier m : e.getModifiers()) {
                  s.append(s.length() == 0 ? " [" : " ").append(m);
              }
              return s.length() == 0 ? "" : s.append(']').toString();
          }

          private static String annotations(Element e) {
              StringBuilder s = new StringBuilder();
              for (AnnotationMirror a : e.getAnnotationMirrors()) {
                  s.append(' ').append(a);
              }
              return s.toString();
          }

          private static String join(List<? extends TypeMirror> types) {
              StringBuilder s = new StringBuilder();
              for (TypeMirror t : types) {
                  s.append(s.length() == 0 ? "" : ", ").append(t);
              }
              return s.toString();
          }

          /**
           * The symbol each reference in the bodies of the methods of the source resolves to. What Lombok or the
           * emulation generated sits at the position of the annotation that generated it, which nothing the source
           * declares does: a generated declaration is left out with everything in it, a generated statement in a
           * method of the source is left out but what it holds of the source's own code is not.
           */
          private static void references(CompilationUnitTree cu, final List<String> lines) {
              final CharSequence text;
              try {
                  text = cu.getSourceFile().getCharContent(true);
              } catch (IOException e) {
                  throw new RuntimeException(e);
              }
              // where the name of each annotation is in the source, from its @ to its end
              final BitSet annotationNames = new BitSet(text.length());
              for (int at = 0; at < text.length(); at++) {
                  if (text.charAt(at) == '@') {
                      int end = at + 1;
                      while (end < text.length() && (Character.isJavaIdentifierPart(text.charAt(end)) ||
                                                      Character.isWhitespace(text.charAt(end)) || text.charAt(end) == '.')) {
                          end++;
                      }
                      if (!text.subSequence(at + 1, end).toString().trim().equals("interface")) {
                          annotationNames.set(at, end);
                      }
                  }
              }
              new TreeScanner<Void, Void>() {
                  private boolean generated;
                  // Lombok reuses, and so moves, trees of a method's signature, such as its thrown types for @Builder
                  private boolean signature;

                  @Override
                  public Void scan(Tree tree, Void p) {
                      if (tree == null) {
                          return null;
                      }
                      boolean outer = generated;
                      int pos = ((JCTree) tree).pos;
                      try {
                          if (tree instanceof ClassTree || tree instanceof MethodTree || tree instanceof VariableTree) {
                              if (isGeneratedDeclaration(tree, pos)) {
                                  return null;
                              }
                              generated = false;
                          } else {
                              generated = !signature && !(tree instanceof AnnotationTree) && pos >= 0 &&
                                          annotationNames.get(pos);
                          }
                          return super.scan(tree, p);
                      } finally {
                          generated = outer;
                      }
                  }

                  /**
                   * javac puts a declaration it parses at its name, or a class at its keyword. Lombok and the
                   * emulation put what they generate at the annotation that generated it or at the field it is for.
                   */
                  private boolean isGeneratedDeclaration(Tree tree, int pos) {
                      if (pos < 0 || pos >= text.length()) {
                          return true;
                      }
                      if (tree instanceof ClassTree) {
                          String name = ((ClassTree) tree).getSimpleName().toString();
                          return !name.isEmpty() && !(startsWith(pos, "class") || startsWith(pos, "interface") ||
                                                      startsWith(pos, "enum") || startsWith(pos, "record"));
                      }
                      if (tree instanceof MethodTree) {
                          Symbol.MethodSymbol sym = ((JCTree.JCMethodDecl) tree).sym;
                          String name = sym != null && sym.isConstructor() ? sym.owner.getSimpleName().toString() :
                                  ((MethodTree) tree).getName().toString();
                          // a generated accessor may be named as the field it is put at
                          if (!startsWith(pos, name)) {
                              return true;
                          }
                          int paren = pos + name.length();
                          while (paren < text.length() && Character.isWhitespace(text.charAt(paren))) {
                              paren++;
                          }
                          return paren >= text.length() || text.charAt(paren) != '(';
                      }
                      return !startsWith(pos, ((VariableTree) tree).getName().toString());
                  }

                  private boolean startsWith(int pos, String word) {
                      int end = pos + word.length();
                      return end <= text.length() && text.subSequence(pos, end).toString().equals(word) &&
                             (end == text.length() || !Character.isJavaIdentifierPart(text.charAt(end)));
                  }

                  @Override
                  public Void visitMethod(MethodTree tree, Void p) {
                      boolean outer = signature;
                      signature = true;
                      try {
                          scan(tree.getModifiers(), p);
                          scan(tree.getReturnType(), p);
                          scan(tree.getTypeParameters(), p);
                          scan(tree.getParameters(), p);
                          scan(tree.getReceiverParameter(), p);
                          scan(tree.getThrows(), p);
                          scan(tree.getDefaultValue(), p);
                      } finally {
                          signature = outer;
                      }
                      return scan(tree.getBody(), p);
                  }

                  @Override
                  public Void visitVariable(VariableTree tree, Void p) {
                      Symbol sym = ((JCTree.JCVariableDecl) tree).sym;
                      if (sym != null && sym.owner instanceof Symbol.ClassSymbol) {
                          // a field: Lombok moves the initializers of some, such as @Builder.Default's
                          return null;
                      }
                      return super.visitVariable(tree, p);
                  }

                  @Override
                  public Void visitAnnotation(AnnotationTree tree, Void p) {
                      return null;
                  }

                  @Override
                  public Void visitMethodInvocation(MethodInvocationTree tree, Void p) {
                      JCTree.JCMethodInvocation invocation = (JCTree.JCMethodInvocation) tree;
                      add("call", TreeInfo.symbol(invocation.meth), invocation.type);
                      return super.visitMethodInvocation(tree, p);
                  }

                  @Override
                  public Void visitNewClass(NewClassTree tree, Void p) {
                      JCTree.JCNewClass newClass = (JCTree.JCNewClass) tree;
                      add("new", newClass.constructor, newClass.type);
                      return super.visitNewClass(tree, p);
                  }

                  @Override
                  public Void visitMemberReference(MemberReferenceTree tree, Void p) {
                      JCTree.JCMemberReference ref = (JCTree.JCMemberReference) tree;
                      add("ref", ref.sym, ref.type);
                      return super.visitMemberReference(tree, p);
                  }

                  @Override
                  public Void visitIdentifier(IdentifierTree tree, Void p) {
                      JCTree.JCIdent id = (JCTree.JCIdent) tree;
                      add("id", id.sym, id.type);
                      return super.visitIdentifier(tree, p);
                  }

                  @Override
                  public Void visitMemberSelect(MemberSelectTree tree, Void p) {
                      JCTree.JCFieldAccess select = (JCTree.JCFieldAccess) tree;
                      add("select", select.sym, select.type);
                      return super.visitMemberSelect(tree, p);
                  }

                  private void add(String kind, Symbol sym, Object type) {
                      if (generated) {
                          return;
                      }
                      StringBuilder line = new StringBuilder("  ").append(kind).append(' ');
                      if (sym == null) {
                          line.append("null");
                      } else {
                          if (sym.owner != null && (sym instanceof Symbol.MethodSymbol || sym.getKind().isField())) {
                              line.append(sym.owner).append('.');
                          }
                          line.append(sym);
                      }
                      // javac numbers captured wildcards across the whole compilation
                      lines.add(line.append(" : ").append(type).toString().replaceAll("capture#[0-9]+", "capture#"));
                  }
              }.scan(cu, null);
          }
      }
      """;
}
