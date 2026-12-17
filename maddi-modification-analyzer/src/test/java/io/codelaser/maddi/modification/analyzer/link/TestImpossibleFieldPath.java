package io.codelaser.maddi.modification.analyzer.link;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.link.impl.MethodLinkedVariablesImpl;
import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Generated XML binding code: each message has a parse method, which hands over to one 'make an object of the type with
 * this name' method when the name is not its own, and casts the result. That method calls every parse method, so its
 * result, an Object, is any of the messages. The cast result had the fields of all of them: an Address with the
 * 'address' and the 'contact' of a Person, which are an Address with ..., one level more with each iteration. Three
 * small messages took 80 seconds, and a parse method had 5,838 links. No object is an Address and a Person.
 */
public class TestImpossibleFieldPath extends CommonTest {

    @Language("java")
    private static final String MESSAGES = """
            package a.b;
            import javax.xml.stream.XMLStreamException;
            import javax.xml.stream.XMLStreamReader;
            class Messages {
                static class Person {
                    private String name;
                    private Address address;
                    private Contact contact;
                    private boolean contactSet;
                    void setName(String param) { this.name = param; }
                    void setAddress(Address param) { this.address = param; }
                    void setContact(Contact param) { contactSet = param != null; this.contact = param; }

                    static Person parse(XMLStreamReader reader) throws Exception {
                        Person object = new Person();
                        try {
                            String type = reader.getAttributeValue("xsi", "type");
                            if (type != null && !"Person".equals(type)) return (Person) Mapper.make(type, reader);
                            object.setName(reader.getElementText());
                            if (reader.isStartElement()) { object.setAddress(Address.parse(reader)); reader.next(); }
                            if (reader.isStartElement()) { object.setContact(Contact.parse(reader)); reader.next(); }
                        } catch (XMLStreamException e) { throw new Exception(e); }
                        return object;
                    }
                }
                static class Address {
                    private String street;
                    void setStreet(String param) { this.street = param; }

                    static Address parse(XMLStreamReader reader) throws Exception {
                        Address object = new Address();
                        String type = reader.getAttributeValue("xsi", "type");
                        if (type != null && !"Address".equals(type)) return (Address) Mapper.make(type, reader);
                        object.setStreet(reader.getElementText());
                        return object;
                    }
                }
                static class Contact {
                    private String phone;
                    void setPhone(String param) { this.phone = param; }

                    static Contact parse(XMLStreamReader reader) throws Exception {
                        Contact object = new Contact();
                        String type = reader.getAttributeValue("xsi", "type");
                        if (type != null && !"Contact".equals(type)) return (Contact) Mapper.make(type, reader);
                        object.setPhone(reader.getElementText());
                        return object;
                    }
                }
                static class Mapper {
                    static Object make(String type, XMLStreamReader reader) throws Exception {
                        if ("Person".equals(type)) return Person.parse(reader);
                        if ("Address".equals(type)) return Address.parse(reader);
                        if ("Contact".equals(type)) return Contact.parse(reader);
                        throw new IllegalStateException(type);
                    }
                }
            }
            """;

    @DisplayName("a cast does not give an object the fields of another class")
    @Test
    public void messages() {
        TypeInfo messages = javaInspector.parse("a.b.Messages", MESSAGES);
        List<Info> order = prepWork(messages);
        // the paths grow with the iterations: one round of the test analyzer does not show them
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder()
                .setMaxIterations(10).setModificationViaReachability(true).build()).analyze(order);
        for (String name : List.of("Person", "Address", "Contact")) {
            MethodInfo parse = messages.findSubType(name).findUniqueMethod("parse", 1);
            String links = String.valueOf(parse.analysis().getOrNull(MethodLinkedVariablesImpl.METHOD_LINKS,
                    MethodLinkedVariablesImpl.class));
            for (String impossible : List.of("address.address", "address.contact", "contact.address",
                    "contact.contact", "parse.address.phone", "parse.contact.street")) {
                assertFalse(links.contains(impossible), () -> name + " has " + impossible + ": " + links);
            }
            if (!"Person".equals(name)) assertFalse(links.contains("parse.address"), links);
            assertTrue(links.length() < 5_000, () -> name + ": " + links.length());
            assertFalse(parse.parameters().getFirst().isUnmodified(), "the reader is read");
        }
    }

    @Language("java")
    private static final String POSSIBLE = """
            package a.b;
            import java.util.ArrayList;
            import java.util.List;
            class X {
                static class Base { }
                static class Sub extends Base { final List<String> list = new ArrayList<>(); }
                interface HasList { }
                static class Impl implements HasList { final List<String> list = new ArrayList<>(); }

                static void viaBase(Base b) { ((Sub) b).list.add("x"); }
                static void viaInterface(HasList h) { ((Impl) h).list.add("x"); }
                static Object same(Object o) { return o; }
                static void viaObject(Sub s) { Sub t = (Sub) same(s); t.list.add("x"); }
            }
            """;

    @DisplayName("a cast down to the object's own class keeps its fields")
    @Test
    public void possible() {
        TypeInfo x = javaInspector.parse("a.b.X", POSSIBLE);
        analyzer.go(prepWork(x));
        for (String name : List.of("viaBase", "viaInterface", "viaObject")) {
            assertFalse(x.findUniqueMethod(name, 1).parameters().getFirst().isUnmodified(), name);
        }
    }
}
