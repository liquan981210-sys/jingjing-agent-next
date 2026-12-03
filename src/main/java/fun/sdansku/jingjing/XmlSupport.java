package fun.sdansku.jingjing;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.xml.sax.ErrorHandler;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

/**
 * 文档解析用到的安全 XML 入口与 DOM 便利方法。
 *
 * 安全策略集中在这里：禁 DOCTYPE、关外部实体与外部 DTD、禁用 XInclude，
 * 并把实体解析器固定成空串——Office 文档是外部输入，不能让 XXE 从文档里读了本机文件。
 */
final class XmlSupport {
    /** 静默的 error handler：默认 handler 会把 "[Fatal Error]" 打进 logcat，噪音且会泄路径。 */
    private static final ErrorHandler QUIET_HANDLER = new ErrorHandler() {
        @Override public void warning(SAXParseException e) {}

        @Override public void error(SAXParseException e) throws SAXException {
            throw e;
        }

        @Override public void fatalError(SAXParseException e) throws SAXException {
            throw e;
        }
    };

    /** 工具类不创建实例。 */
    private XmlSupport() {}

    /** 用加固过的工厂解析一段 XML。 */
    static Document parse(byte[] xml /* XML 字节 */) throws IOException {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(false);
        factory.setExpandEntityReferences(false);
        factory.setIgnoringComments(true);
        feature(factory, "http://apache.org/xml/features/disallow-doctype-decl", true);
        feature(factory, "http://xml.org/sax/features/external-general-entities", false);
        feature(factory, "http://xml.org/sax/features/external-parameter-entities", false);
        feature(factory, "http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        try {
            factory.setXIncludeAware(false);
        } catch (RuntimeException ignored) {
            // 部分 Android 版本文档不认这个开关，忽略。
        }
        try {
            DocumentBuilder builder = factory.newDocumentBuilder();
            // 实体一律解析成空串：即使上面的 feature 在某个版本失效，也读不到外部文件。
            builder.setEntityResolver((publicId, systemId) -> new InputSource(new StringReader("")));
            builder.setErrorHandler(QUIET_HANDLER);
            return builder.parse(new ByteArrayInputStream(xml));
        } catch (ParserConfigurationException | SAXException | IOException e) {
            throw new IOException("XML 解析失败，文件可能不是标准 Office 文档。", e);
        }
    }

    /** 逐个打开加固开关；平台不支持的忽略。 */
    private static void feature(DocumentBuilderFactory factory /* 解析工厂 */,
                                String name /* 开关名 */, boolean value /* 开关值 */) {
        try {
            factory.setFeature(name, value);
        } catch (ParserConfigurationException ignored) {
            // 平台不支持该 feature 就算了，靠 EntityResolver 兜底。
        }
    }

    /** 去掉命名空间前缀后的名字。 */
    static String localName(Node node /* 目标节点 */) {
        String name = node.getNodeName();
        if (name == null) return "";
        int colon = name.indexOf(':');
        return colon < 0 ? name : name.substring(colon + 1);
    }

    /** 不区分大小写取属性值，缺失返回 null。 */
    static String attr(Element element /* 目标元素 */, String name /* 属性名 */) {
        NamedNodeMap attrs = element.getAttributes();
        if (attrs == null) return null;
        for (int i = 0; i < attrs.getLength(); i++) {
            Node attribute = attrs.item(i);
            if (name.equalsIgnoreCase(localName(attribute))) return attribute.getNodeValue();
        }
        return null;
    }

    /** 取第一个同名直接子元素，没有返回 null。 */
    static Element firstChild(Element parent /* 父元素 */, String name /* 子元素名 */) {
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node.getNodeType() == Node.ELEMENT_NODE && name.equalsIgnoreCase(localName(node))) {
                return (Element) node;
            }
        }
        return null;
    }

    /** 取全部同名直接子元素。 */
    static List<Element> children(Element parent /* 父元素 */, String name /* 子元素名 */) {
        List<Element> out = new ArrayList<>();
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node.getNodeType() == Node.ELEMENT_NODE && name.equalsIgnoreCase(localName(node))) {
                out.add((Element) node);
            }
        }
        return out;
    }

    /** 深度遍历，收集所有同名后代（含自身）。 */
    static List<Element> collect(Element root /* 起点 */, String name /* 目标名 */) {
        List<Element> out = new ArrayList<>();
        gather(root, name, out);
        return out;
    }

    /** 递归收集同名元素。 */
    private static void gather(Element element /* 当前元素 */, String name /* 目标名 */,
                               List<Element> out /* 收集结果 */) {
        if (name.equalsIgnoreCase(localName(element))) out.add(element);
        for (Node node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node.getNodeType() == Node.ELEMENT_NODE) gather((Element) node, name, out);
        }
    }

    /** 取指定子元素的文本，缺失返回空串。 */
    static String textOf(Element parent /* 父元素 */, String name /* 子元素名 */) {
        Element child = firstChild(parent, name);
        return child == null ? "" : child.getTextContent();
    }
}