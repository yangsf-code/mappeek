package mappeek;

import com.github.javaparser.ast.body.MethodDeclaration;

import java.nio.file.Path;

/**
 * 方法索引中的一条引用：记录方法声明、所在文件与类名，用于调用链追踪时去重。
 *
 * 原为 MapPeek 内嵌类，拆分后独立成文件。
 */
final class MethodRef {
    MethodDeclaration md;
    Path file;
    String className;

    String key() {
        return file + "#" + className + "#" + md.getNameAsString() + "#" + md.getRange().map(r -> r.begin.line).orElse(0);
    }
}
