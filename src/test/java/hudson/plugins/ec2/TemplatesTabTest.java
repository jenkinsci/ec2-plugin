package hudson.plugins.ec2;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.sameInstance;

import hudson.util.FormValidation;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import jenkins.model.Jenkins;
import org.htmlunit.HttpMethod;
import org.htmlunit.Page;
import org.htmlunit.WebRequest;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlPage;
import org.htmlunit.util.NameValuePair;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class TemplatesTabTest {

    private JenkinsRule r;

    private EC2Cloud cloud;

    private boolean systemReadEnabled;

    @BeforeEach
    void setUp(JenkinsRule rule) throws Exception {
        r = rule;
        systemReadEnabled = Jenkins.SYSTEM_READ.getEnabled();
        Jenkins.SYSTEM_READ.setEnabled(true);
        r.jenkins.setSecurityRealm(r.createDummySecurityRealm());
        r.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER)
                .everywhere()
                .to("admin")
                .grant(Jenkins.READ, Jenkins.SYSTEM_READ)
                .everywhere()
                .to("reader"));
        cloud = new EC2Cloud(
                "ec2",
                true,
                null,
                "us-east-1",
                null,
                null,
                null,
                new ArrayList<>(List.of(TemplateNamesTest.template("first"), TemplateNamesTest.template("second"))),
                null,
                null);
        r.jenkins.clouds.add(cloud);
    }

    @AfterEach
    void tearDown() {
        Jenkins.SYSTEM_READ.setEnabled(systemReadEnabled);
    }

    @Test
    void cloudPageHasTheTabAndTheTabListsTheTemplates() throws Exception {
        try (JenkinsRule.WebClient wc = r.createWebClient().login("admin")) {
            HtmlPage page = wc.goTo(cloud.getUrl());
            assertThat(page.getAnchorByText("Templates").getHrefAttribute(), containsString("templates"));

            HtmlPage list = wc.goTo(cloud.getUrl() + "templates");
            assertThat(list.getAnchorByText("first").getHrefAttribute(), containsString("template/first/"));
            assertThat(list.getAnchorByText("second"), notNullValue());
            assertThat(list.getElementsByName("newTemplate").size(), is(1));
        }
    }

    @Test
    void readersCanViewButNotChange() throws Exception {
        try (JenkinsRule.WebClient wc = r.createWebClient().login("reader")) {
            wc.getOptions().setThrowExceptionOnScriptError(false);
            HtmlPage list = wc.goTo(cloud.getUrl() + "templates");
            assertThat(list.getAnchorByText("first"), notNullValue());
            assertThat(list.getElementsByName("newTemplate").size(), is(0));

            HtmlPage page = wc.goTo(cloud.getUrl() + "template/first/");
            assertThat(page.getWebResponse().getContentAsString(), containsString("ami-first"));

            wc.setThrowExceptionOnFailingStatusCode(false);
            assertThat(
                    post(wc, "createTemplate", "name", "new").getWebResponse().getStatusCode(), is(403));
            assertThat(post(wc, "template/first/doDelete").getWebResponse().getStatusCode(), is(403));
            assertThat(post(wc, "template/first/configSubmit").getWebResponse().getStatusCode(), is(403));
            assertThat(post(wc, "submitNewTemplate").getWebResponse().getStatusCode(), is(403));
            assertThat(
                    post(wc, "reorderTemplates", "template", "second", "template", "first")
                            .getWebResponse()
                            .getStatusCode(),
                    is(403));
            assertThat(names(), contains("first", "second"));
        }
    }

    @Test
    void templatePageSavesItsFields() throws Exception {
        try (JenkinsRule.WebClient wc = r.createWebClient().login("admin")) {
            HtmlForm form = wc.goTo(cloud.getUrl() + "template/first/").getFormByName("config");
            form.getInputByName("_.labelString").setValue("linux docker");
            form.getInputByName("_.ami").setValue("ami-changed");
            r.submit(form);
        }
        SlaveTemplate saved = cloud().getTemplateByName("first");
        assertThat(saved.getLabelString(), is("linux docker"));
        assertThat(saved.getAmi(), is("ami-changed"));
        assertThat(saved.getParent(), sameInstance(cloud()));
        assertThat(names(), contains("first", "second"));
    }

    @Test
    void renamingChangesTheUrl() throws Exception {
        try (JenkinsRule.WebClient wc = r.createWebClient().login("admin")) {
            HtmlForm form = wc.goTo(cloud.getUrl() + "template/first/").getFormByName("config");
            form.getInputByName("_.name").setValue("renamed");
            r.submit(form);

            assertThat(names(), contains("renamed", "second"));
            assertThat(
                    wc.goTo(cloud.getUrl() + "template/renamed/")
                            .getWebResponse()
                            .getContentAsString(),
                    containsString("ami-first"));
            assertThat(
                    wc.goTo(cloud.getUrl() + "templates")
                            .getAnchorByText("renamed")
                            .getHrefAttribute(),
                    containsString("template/renamed/"));
        }
    }

    @Test
    void namesMustBeUnique() throws Exception {
        try (JenkinsRule.WebClient wc = r.createWebClient().login("admin")) {
            HtmlForm form = wc.goTo(cloud.getUrl() + "template/first/").getFormByName("config");
            form.getInputByName("_.name").setValue("second");
            wc.setThrowExceptionOnFailingStatusCode(false);
            assertThat(r.submit(form).getWebResponse().getStatusCode(), is(400));
            assertThat(
                    post(wc, "createTemplate", "name", "second")
                            .getWebResponse()
                            .getStatusCode(),
                    is(400));
            assertThat(
                    post(wc, "createTemplate", "name", "second", "from", "first")
                            .getWebResponse()
                            .getStatusCode(),
                    is(400));
            assertThat(
                    post(wc, "createTemplate", "name", "a/b").getWebResponse().getStatusCode(), is(400));
        }
        assertThat(names(), contains("first", "second"));

        SlaveTemplate.DescriptorImpl descriptor = r.jenkins.getDescriptorByType(SlaveTemplate.DescriptorImpl.class);
        assertThat(descriptor.doCheckName("second", "ec2", "first").kind, is(FormValidation.Kind.ERROR));
        assertThat(descriptor.doCheckName("first", "ec2", "first").kind, is(FormValidation.Kind.OK));
        assertThat(descriptor.doCheckName("third", "ec2", "first").kind, is(FormValidation.Kind.OK));
        assertThat(descriptor.doCheckName("second", "ec2", "").kind, is(FormValidation.Kind.ERROR));
        assertThat(descriptor.doCheckName("", "ec2", "").kind, is(FormValidation.Kind.ERROR));
    }

    @Test
    void createsTemplateFromTheFormOfANewTemplate() throws Exception {
        try (JenkinsRule.WebClient wc = r.createWebClient().login("admin")) {
            HtmlPage page = (HtmlPage) post(wc, "createTemplate", "name", "third");
            HtmlForm form = page.getFormByName("config");
            assertThat(form.getInputByName("_.name").getValue(), is("third"));
            form.getInputByName("_.ami").setValue("ami-third");
            r.submit(form);
        }
        assertThat(names(), contains("first", "second", "third"));
        SlaveTemplate created = cloud().getTemplateByName("third");
        assertThat(created.getAmi(), is("ami-third"));
        assertThat(created.getDescription(), is("third"));
        assertThat(created.getParent(), sameInstance(cloud()));
    }

    @Test
    void copiesATemplate() throws Exception {
        try (JenkinsRule.WebClient wc = r.createWebClient().login("admin")) {
            HtmlForm form =
                    ((HtmlPage) post(wc, "createTemplate", "name", "copy", "from", "second")).getFormByName("config");
            assertThat("the copy is added once its form is submitted", names(), contains("first", "second"));
            assertThat(form.getInputByName("_.ami").getValue(), is("ami-second"));
            r.submit(form);
        }
        assertThat(names(), contains("first", "second", "copy"));
        SlaveTemplate copy = cloud().getTemplateByName("copy");
        assertThat(copy.getAmi(), is("ami-second"));
        assertThat(copy.getLabelString(), is("linux"));
        assertThat(copy.getDescription(), is("copy"));
        assertThat(copy.getParent(), sameInstance(cloud()));
        assertThat(cloud().getTemplateByName("second").getDescription(), is("second"));
    }

    @Test
    void copiesGetADescriptionNoOtherTemplateHas() throws Exception {
        try (JenkinsRule.WebClient wc = r.createWebClient().login("admin")) {
            HtmlForm form = wc.goTo(cloud.getUrl() + "template/first/").getFormByName("config");
            form.getInputByName("_.name").setValue("renamed");
            r.submit(form);

            r.submit(
                    ((HtmlPage) post(wc, "createTemplate", "name", "first", "from", "second")).getFormByName("config"));
        }
        assertThat(cloud().getTemplateByName("first").getDescription(), is("first-2"));
        assertThat(cloud().getTemplate("first"), sameInstance(cloud().getTemplateByName("renamed")));
    }

    @Test
    void newTemplatesGetADescriptionNoOtherTemplateHas() throws Exception {
        try (JenkinsRule.WebClient wc = r.createWebClient().login("admin")) {
            HtmlForm form = wc.goTo(cloud.getUrl() + "template/first/").getFormByName("config");
            form.getInputByName("_.name").setValue("renamed");
            r.submit(form);

            form = ((HtmlPage) post(wc, "createTemplate", "name", "first")).getFormByName("config");
            form.getInputByName("_.ami").setValue("ami-new");
            r.submit(form);
        }
        assertThat(cloud().getTemplateByName("first").getDescription(), is("first-2"));
        assertThat(cloud().getTemplate("first"), sameInstance(cloud().getTemplateByName("renamed")));
    }

    @Test
    void descriptionsOfNewAndChangedTemplatesMustBeUnique() throws Exception {
        try (JenkinsRule.WebClient wc = r.createWebClient().login("admin")) {
            wc.setThrowExceptionOnFailingStatusCode(false);
            HtmlForm form = ((HtmlPage) post(wc, "createTemplate", "name", "third")).getFormByName("config");
            form.getInputByName("_.description").setValue("first");
            assertThat(r.submit(form).getWebResponse().getStatusCode(), is(400));

            form = wc.goTo(cloud.getUrl() + "template/second/").getFormByName("config");
            form.getInputByName("_.description").setValue("first");
            assertThat(r.submit(form).getWebResponse().getStatusCode(), is(400));
        }
        assertThat(names(), contains("first", "second"));
        assertThat(cloud().getTemplateByName("second").getDescription(), is("second"));
    }

    @Test
    void deletesATemplate() throws Exception {
        try (JenkinsRule.WebClient wc = r.createWebClient().login("admin")) {
            Page page = post(wc, "template/first/doDelete");
            assertThat(page.getUrl().toString(), containsString(cloud.getUrl() + "templates"));
        }
        assertThat(names(), contains("second"));
    }

    @Test
    void reordersTheTemplates() throws Exception {
        cloud().addTemplate(TemplateNamesTest.template("third"));
        try (JenkinsRule.WebClient wc = r.createWebClient().login("admin")) {
            post(wc, "reorderTemplates", "template", "third", "template", "first");
        }
        assertThat(
                "templates not sent keep their order after the others", names(), contains("third", "first", "second"));
    }

    @Test
    void savingTheCloudKeepsItsTemplates() throws Exception {
        List<SlaveTemplate> before = cloud.getTemplates();
        try (JenkinsRule.WebClient wc = r.createWebClient().login("admin")) {
            r.submit(wc.goTo(cloud.getUrl() + "configure").getFormByName("config"));
        }
        EC2Cloud saved = cloud();
        assertThat(names(), contains("first", "second"));
        assertThat(saved.getTemplateByName("first").getAmi(), is(before.get(0).getAmi()));
        assertThat(saved.getTemplates().get(0).getParent(), sameInstance(saved));
    }

    @Test
    void aRefusedRenameOfTheCloudLeavesItsTemplatesAlone() throws Exception {
        r.jenkins.clouds.add(new EC2Cloud("other", true, null, "us-east-1", null, null, null, List.of(), null, null));
        try (JenkinsRule.WebClient wc = r.createWebClient().login("admin")) {
            wc.setThrowExceptionOnFailingStatusCode(false);
            HtmlForm form = wc.goTo(cloud.getUrl() + "configure").getFormByName("config");
            form.getInputByName("_.name").setValue("other");
            assertThat(r.submit(form).getWebResponse().getStatusCode(), is(400));
        }
        assertThat(cloud(), sameInstance(cloud));
        assertThat(cloud.getTemplateByName("first").getParent(), sameInstance(cloud));
    }

    private Page post(JenkinsRule.WebClient wc, String path, String... parameters) throws Exception {
        WebRequest request = new WebRequest(new URL(r.getURL(), cloud.getUrl() + path), HttpMethod.POST);
        List<NameValuePair> pairs = new ArrayList<>();
        for (int i = 0; i < parameters.length; i += 2) {
            pairs.add(new NameValuePair(parameters[i], parameters[i + 1]));
        }
        request.setRequestParameters(pairs);
        return wc.getPage(wc.addCrumb(request));
    }

    private EC2Cloud cloud() {
        return (EC2Cloud) r.jenkins.getCloud("ec2");
    }

    private List<String> names() {
        return cloud().getTemplates().stream().map(SlaveTemplate::getName).toList();
    }
}
