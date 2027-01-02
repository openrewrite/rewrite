/*
 * Copyright 2020 the original author or authors.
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
package org.openrewrite.xml;

import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.FormattingListener;
import org.openrewrite.SourceFile;
import org.openrewrite.TreeVisitor;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.ToBeRemoved;
import org.openrewrite.xml.format.AutoFormatVisitor;
import org.openrewrite.xml.internal.LineStart;
import org.openrewrite.xml.tree.Xml;

import javax.annotation.CheckReturnValue;

public class XmlVisitor<P> extends TreeVisitor<Xml, P> {

    @Override
    public boolean isAcceptable(SourceFile sourceFile, P p) {
        return sourceFile instanceof Xml.Document;
    }

    @Override
    public String getLanguage() {
        return "xml";
    }

    /// @deprecated Passes `getCursor()` as the parent, which fails when formatting the visited element itself.
    /// Use [#maybeAutoFormat(Xml, Xml, Xml, Object, Cursor)] with the cursor of its parent.
    @Deprecated
    @ToBeRemoved(after = "2027-04-02", reason = "Passes the wrong parent cursor")
    @CheckReturnValue
    public <X extends Xml> X maybeAutoFormat(X before, X after, P p) {
        return maybeAutoFormat(before, after, p, getCursor());
    }

    /// @deprecated Use [#maybeAutoFormat(Xml, Xml, Xml, Object, Cursor)].
    @Deprecated
    @ToBeRemoved(after = "2027-04-02", reason = "Only called by the overload without a cursor")
    @CheckReturnValue
    public <X extends Xml> X maybeAutoFormat(X before, X after, P p, Cursor cursor) {
        return maybeAutoFormat(before, after, null, p, cursor);
    }

    @CheckReturnValue
    public <X extends Xml> X maybeAutoFormat(X before, X after, @Nullable Xml stopAfter, P p, Cursor cursor) {
        if (before != after) {
            FormattingListener.beforeFormat(after, stopAfter, cursor);
            //noinspection unchecked
            X formatted = (X) new AutoFormatVisitor<>(stopAfter).visitNonNull(after, p, cursor);
            // what changed in place keeps the indentation of the line it starts, however the document is indented
            //noinspection unchecked
            return (X) formatted.withPrefix(LineStart.keep(formatted.getPrefix(), before.getPrefix(), after.getPrefix()));
        }
        return after;
    }

    @CheckReturnValue
    public <X extends Xml> X autoFormat(X j, P p) {
        return autoFormat(j, p, getCursor().getParentOrThrow());
    }

    @CheckReturnValue
    public <X extends Xml> X autoFormat(X j, P p, Cursor cursor) {
        return autoFormat(j, null, p, cursor);
    }

    @CheckReturnValue
    public <X extends Xml> X autoFormat(X j, @Nullable Xml stopAfter, P p, Cursor cursor) {
        FormattingListener.beforeFormat(j, stopAfter, cursor);
        //noinspection unchecked
        return (X) new AutoFormatVisitor<>(stopAfter).visitNonNull(j, p, cursor);
    }

    public Xml visitDocument(Xml.Document document, P p) {
        Xml.Document d = document;
        d = d.withMarkers(visitMarkers(d.getMarkers(), p));
        d = d.withProlog(visitAndCast(d.getProlog(), p));
        return d.withRoots(ListUtils.map(d.getRoots(), r -> visitAndCast(r, p)));
    }

    public Xml visitXmlDecl(Xml.XmlDecl xmlDecl, P p) {
        Xml.XmlDecl x = xmlDecl.withMarkers(visitMarkers(xmlDecl.getMarkers(), p));
        return x.withAttributes(ListUtils.map(x.getAttributes(), a -> visitAndCast(a, p)));
    }

    public Xml visitProcessingInstruction(Xml.ProcessingInstruction processingInstruction, P p) {
        Xml.ProcessingInstruction pi = processingInstruction.withMarkers(visitMarkers(processingInstruction.getMarkers(), p));
        return pi.withProcessingInstructions(visitAndCast(pi.getProcessingInstructions(), p));
    }

    public Xml visitTag(Xml.Tag tag, P p) {
        Xml.Tag t = tag;
        t = t.withMarkers(visitMarkers(t.getMarkers(), p));
        t = t.withAttributes(ListUtils.map(t.getAttributes(), a -> visitAndCast(a, p)));
        if (t.getContent() != null) {
            t = t.withContent(ListUtils.map(t.getContent(), c -> visitAndCast(c, p)));
        }
        return t.withClosing(visitAndCast(t.getClosing(), p));
    }

    public Xml visitTagClosing(Xml.Tag.Closing closing, P p) {
        return closing.withMarkers(visitMarkers(closing.getMarkers(), p));
    }

    public Xml visitAttribute(Xml.Attribute attribute, P p) {
        Xml.Attribute a = attribute;
        a = a.withMarkers(visitMarkers(a.getMarkers(), p));
        return a.withValue(visitAndCast(a.getValue(), p));
    }

    public Xml visitAttributeValue(Xml.Attribute.Value value, P p) {
        return value.withMarkers(visitMarkers(value.getMarkers(), p));
    }

    public Xml visitCharData(Xml.CharData charData, P p) {
        return charData.withMarkers(visitMarkers(charData.getMarkers(), p));
    }

    public Xml visitComment(Xml.Comment comment, P p) {
        return comment.withMarkers(visitMarkers(comment.getMarkers(), p));
    }

    public Xml visitDocTypeDecl(Xml.DocTypeDecl docTypeDecl, P p) {
        Xml.DocTypeDecl d = docTypeDecl;
        d = d.withMarkers(visitMarkers(d.getMarkers(), p));
        d = d.withInternalSubset(ListUtils.map(d.getInternalSubset(), i -> visitAndCast(i, p)));
        return d.withExternalSubsets(visitAndCast(d.getExternalSubsets(), p));
    }

    public Xml visitDocTypeDeclExternalSubsets(Xml.DocTypeDecl.ExternalSubsets externalSubsets, P p) {
        Xml.DocTypeDecl.ExternalSubsets e = externalSubsets;
        e = e.withMarkers(visitMarkers(e.getMarkers(), p));
        return e.withElements(ListUtils.map(e.getElements(), i -> visitAndCast(i, p)));
    }

    public Xml visitProlog(Xml.Prolog prolog, P p) {
        Xml.Prolog pl = prolog;
        pl = pl.withMarkers(visitMarkers(pl.getMarkers(), p));
        pl = pl.withXmlDecl(visitAndCast(prolog.getXmlDecl(), p));
        return pl.withMisc(ListUtils.map(pl.getMisc(), m -> visitAndCast(m, p)));
    }

    public Xml visitIdent(Xml.Ident ident, P p) {
        return ident.withMarkers(visitMarkers(ident.getMarkers(), p));
    }

    public Xml visitElement(Xml.Element element, P p) {
        Xml.Element e = element;
        e = e.withMarkers(visitMarkers(e.getMarkers(), p));
        return e.withSubset(ListUtils.map(e.getSubset(), i -> visitAndCast(i, p)));
    }

    public Xml visitJspDirective(Xml.JspDirective jspDirective, P p) {
        Xml.JspDirective j = jspDirective;
        j = j.withMarkers(visitMarkers(j.getMarkers(), p));
        return j.withAttributes(ListUtils.map(j.getAttributes(), a -> visitAndCast(a, p)));
    }

    public Xml visitJspScriptlet(Xml.JspScriptlet jspScriptlet, P p) {
        return jspScriptlet.withMarkers(visitMarkers(jspScriptlet.getMarkers(), p));
    }

    public Xml visitJspExpression(Xml.JspExpression jspExpression, P p) {
        return jspExpression.withMarkers(visitMarkers(jspExpression.getMarkers(), p));
    }

    public Xml visitJspDeclaration(Xml.JspDeclaration jspDeclaration, P p) {
        return jspDeclaration.withMarkers(visitMarkers(jspDeclaration.getMarkers(), p));
    }

    public Xml visitJspComment(Xml.JspComment jspComment, P p) {
        return jspComment.withMarkers(visitMarkers(jspComment.getMarkers(), p));
    }
}
