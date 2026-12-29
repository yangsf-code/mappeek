package mappeek;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MemberValuePair;
import com.github.javaparser.ast.expr.NormalAnnotationExpr;
import com.github.javaparser.ast.expr.SingleMemberAnnotationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;

import java.util.List;

/**
 * 注解取值与 JavaDoc 文本处理：把 Spring / Swagger 注解以及注释正文
 * 归一成接口标题、说明、字段描述等纯文本。
 *
 * 全部为无状态静态方法，原为 Analyzer 的内部实现，拆分后独立成文件；处理规则未改动。
 */
final class DocText {

    static boolean isController(ClassOrInterfaceDeclaration cls) {
        return cls.getAnnotations().stream()
                .map(a -> a.getName().getIdentifier())
                .anyMatch(n -> n.equals("RestController") || n.equals("Controller"));
    }

    static AnnotationExpr mappingAnnotation(MethodDeclaration md) {
        for (AnnotationExpr a : md.getAnnotations()) {
            if (MapPeek.MAPPING_ANNOTATIONS.contains(a.getName().getIdentifier())) {
                return a;
            }
        }
        return null;
    }

    static AnnotationExpr annotation(MethodDeclaration md, String simpleName) {
        for (AnnotationExpr a : md.getAnnotations()) {
            if (a.getName().getIdentifier().equals(simpleName)) {
                return a;
            }
        }
        return null;
    }

    static String annotationStringOnMethodOrParams(MethodDeclaration md, String simpleName) {
        AnnotationExpr a = annotation(md, simpleName);
        if (a != null) {
            return annotationStringValue(a);
        }
        for (Parameter p : md.getParameters()) {
            for (AnnotationExpr pa : p.getAnnotations()) {
                if (pa.getName().getIdentifier().equals(simpleName)) {
                    return annotationStringValue(pa);
                }
            }
        }
        return null;
    }

    static String annotationStringValue(AnnotationExpr a) {
        if (a instanceof SingleMemberAnnotationExpr sm) {
            return sm.getMemberValue() instanceof StringLiteralExpr s ? s.asString() : null;
        }
        if (a instanceof NormalAnnotationExpr na) {
            for (MemberValuePair pair : na.getPairs()) {
                if (pair.getNameAsString().equals("value")
                        && pair.getValue() instanceof StringLiteralExpr s) {
                    return s.asString();
                }
            }
        }
        return null;
    }

    static String annotationNamedValue(AnnotationExpr a, String name) {
        if (a instanceof NormalAnnotationExpr na) {
            for (MemberValuePair pair : na.getPairs()) {
                if (pair.getNameAsString().equals(name)
                        && pair.getValue() instanceof StringLiteralExpr s) {
                    return s.asString();
                }
            }
        }
        return null;
    }

    static String trimTitle(String text) {
        String t = text.trim();
        while (!t.isEmpty() && (t.endsWith("。") || t.endsWith("."))) {
            t = t.substring(0, t.length() - 1).trim();
        }
        return t;
    }

    static boolean matchesAnnotation(AnnotationExpr a, String name) {
        String actual = a.getNameAsString();
        return actual.equals(name) || actual.endsWith("." + name);
    }

    static AnnotationExpr classAnnotation(ClassOrInterfaceDeclaration cls, String simpleName) {
        for (AnnotationExpr a : cls.getAnnotations()) {
            if (a.getName().getIdentifier().equals(simpleName)) {
                return a;
            }
        }
        return null;
    }

    static String annotationArrayFirst(AnnotationExpr a, String name) {
        if (a instanceof NormalAnnotationExpr na) {
            for (MemberValuePair pair : na.getPairs()) {
                if (pair.getNameAsString().equals(name)
                        && pair.getValue() instanceof ArrayInitializerExpr arr
                        && !arr.getValues().isEmpty()
                        && arr.getValues().get(0) instanceof StringLiteralExpr s) {
                    return s.asString();
                }
            }
        }
        return null;
    }

    static boolean isText(String v) {
        return v != null && !v.isBlank();
    }

    static String javadocTitle(String raw) {
        String body = javadocBody(raw);
        if (body == null) {
            return null;
        }
        int cut = firstSentenceEnd(body);
        String text = stripInlineHtml(cut > 0 ? body.substring(0, cut) : body);
        return text.isEmpty() ? null : truncate(text, 120);
    }

    static String javadocRest(String raw) {
        String body = javadocBody(raw);
        if (body == null) {
            return null;
        }
        int cut = firstSentenceEnd(body);
        if (cut <= 0) {
            return null;
        }
        String text = stripInlineHtml(body.substring(cut));
        return text.isEmpty() ? null : truncate(text, 500);
    }

    static String javadocBody(String raw) {
        if (raw == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (String line : raw.split("\\R")) {
            String t = line.trim().replaceFirst("^\\*+", "").trim();
            if (t.startsWith("@")) {
                break;
            }
            if (!t.isEmpty()) {
                sb.append(t).append(' ');
            }
        }
        String text = sb.toString().replaceAll("\\s+", " ").trim();
        return text.isEmpty() ? null : text;
    }

    static int firstSentenceEnd(String text) {
        int best = -1;
        for (String sep : new String[]{"。", "！", "？", ". "}) {
            int i = text.indexOf(sep);
            if (i < 0) {
                continue;
            }
            int end = i + sep.length();
            if (best < 0 || end < best) {
                best = end;
            }
        }
        return best;
    }

    static String stripInlineHtml(String text) {
        return text.replaceAll("<[^>]+>", "")
                .replaceAll("\\{@\\w+\\s+([^}]*)}", "$1")
                .trim();
    }

    static String truncate(String text, int max) {
        return text.length() > max ? text.substring(0, max) + "…" : text;
    }

}
