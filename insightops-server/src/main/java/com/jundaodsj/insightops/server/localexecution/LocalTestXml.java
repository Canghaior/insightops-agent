package com.jundaodsj.insightops.server.localexecution;

import com.jundaodsj.insightops.report.application.BuildEvidence.Counts;
import com.jundaodsj.insightops.report.application.BuildEvidence.Status;
import com.jundaodsj.insightops.report.application.BuildEvidence.TestCase;
import org.w3c.dom.Element;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

final class LocalTestXml {
    private static final int MAX_CASES = 10_000;

    private LocalTestXml() {}

    static List<TestCase> read(Path path) throws IOException {
        var factory = DocumentBuilderFactory.newInstance();
        try (var input = Files.newInputStream(path)) {
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setXIncludeAware(false);
            var parser = factory.newDocumentBuilder();
            parser.setErrorHandler(new DefaultHandler());
            var root = parser.parse(input).getDocumentElement();
            if ("testsuite".equals(root.getTagName())) return List.copyOf(readSuite(root, 0));
            if (!"testsuites".equals(root.getTagName())) throw new IOException("JUnit XML 缺少测试套件。");
            var cases = new ArrayList<TestCase>();
            for (var suite : children(root, "testsuite")) cases.addAll(readSuite(suite, cases.size()));
            verifyCounts(root, Counts.from(cases));
            return List.copyOf(cases);
        } catch (SAXException | ParserConfigurationException e) {
            throw new IOException("JUnit XML 无法安全解析。", e);
        }
    }

    private static List<TestCase> readSuite(Element suite, int offset) throws IOException {
        var results = new ArrayList<TestCase>();
        String suiteName = identity(suite, "name", "JUnit");
        for (var test : children(suite, "testcase")) {
            if (offset + results.size() >= MAX_CASES) throw new IOException("JUnit XML 的测试用例超过上限。");
            var status = Status.PASSED;
            for (var element : children(test, null)) {
                var outcome = switch (element.getTagName()) {
                    case "failure" -> Status.FAILURE;
                    case "error" -> Status.ERROR;
                    case "skipped" -> Status.SKIPPED;
                    case "system-out", "system-err", "properties" -> null;
                    default -> throw new IOException("JUnit XML 使用未识别的测试结果。");
                };
                if (outcome == null) continue;
                if (status != Status.PASSED) throw new IOException("JUnit XML 同一用例有多个结果。");
                status = outcome;
            }
            switch (test.getAttribute("status")) {
                case "notrun" -> {
                    if (status == Status.PASSED) status = Status.SKIPPED;
                }
                case "fail" -> {
                    if (status != Status.FAILURE && status != Status.ERROR) {
                        throw new IOException("CTest XML 标记失败，但缺少失败原件。");
                    }
                }
                case "", "run" -> { }
                default -> throw new IOException("JUnit XML 使用未识别的状态。");
            }
            results.add(new TestCase(null, suiteName, identity(test, "classname", suiteName),
                    identity(test, "name", null), offset + results.size() + 1, status, "", "", ""));
        }
        verifyCounts(suite, Counts.from(results));
        return results;
    }

    private static List<Element> children(Element parent, String tag) {
        var result = new ArrayList<Element>();
        for (var node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && (tag == null || tag.equals(element.getTagName()))) result.add(element);
        }
        return result;
    }

    private static String identity(Element element, String attribute, String fallback) throws IOException {
        String value = element.getAttribute(attribute).strip();
        if (value.isEmpty() && fallback != null) return fallback;
        if (value.isEmpty() || value.length() > 600 || value.codePoints().anyMatch(Character::isISOControl)) {
            throw new IOException("JUnit XML 的测试身份缺失或无效。");
        }
        return value;
    }

    private static void verifyCounts(Element element, Counts counts) throws IOException {
        checkCount(element, "tests", counts.total());
        checkCount(element, "failures", counts.failures());
        checkCount(element, "errors", counts.errors());
        checkCount(element, "skipped", counts.skipped());
    }

    private static void checkCount(Element element, String attribute, int actual) throws IOException {
        if (element.hasAttribute(attribute) && !Integer.toString(actual).equals(element.getAttribute(attribute))) {
            throw new IOException("JUnit XML 声明的计数与实际用例不一致。");
        }
    }
}
