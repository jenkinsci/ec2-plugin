package hudson.plugins.ec2;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

import hudson.model.Failure;
import hudson.model.Node;
import java.nio.file.Files;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.jvnet.hudson.test.recipes.LocalData;
import software.amazon.awssdk.services.ec2.model.InstanceType;

@WithJenkins
class TemplateNamesTest {

    private static final List<String> NAMES =
            List.of("Linux build", "Linux build-2", "ami-3333", "Linux build-2-2", "template", "Windows- x64-arm");

    private JenkinsRule r;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        r = rule;
    }

    @Test
    @LocalData
    void namesForOldConfiguration() throws Exception {
        assertThat(names(), is(NAMES));

        r.jenkins.reload();
        assertThat("the same names before the configuration is saved", names(), is(NAMES));

        r.jenkins.save();
        String xml = Files.readString(r.jenkins.getRootDir().toPath().resolve("config.xml"));
        assertThat(xml, containsString("<name>Linux build-2</name>"));
        r.jenkins.reload();
        assertThat(names(), is(NAMES));

        EC2Cloud cloud = cloud();
        assertThat(cloud.getTemplateByName("Linux build-2").getAmi(), is("ami-2222"));
        assertThat(
                "a description keeps finding the template with that description",
                cloud.getTemplate("Linux build-2"),
                sameInstance(cloud.getTemplates().get(3)));
        assertThat(
                "agents know their template by its description",
                cloud.getTemplateByDescription("Linux build-2"),
                sameInstance(cloud.getTemplates().get(3)));
        assertThat(cloud.getTemplateByName("ami-3333").getParent(), sameInstance(cloud));
    }

    @Test
    void namesGivenAreKeptAndDuplicatesRenamed() {
        SlaveTemplate first = template("same", null);
        SlaveTemplate second = template("same", "same");
        SlaveTemplate third = template("other", "same");
        TemplateNames.assign(List.of(first, second, third));
        assertThat(List.of(first.getName(), second.getName(), third.getName()), contains("same-2", "same", "same-3"));
    }

    @Test
    void namesThatAreNotGoodNamesAreReplaced() {
        SlaveTemplate parent = template("up", "..");
        SlaveTemplate slash = template("other", "a/b");
        TemplateNames.assign(List.of(parent, slash));
        assertThat(List.of(parent.getName(), slash.getName()), contains("up", "a-b"));
    }

    @Test
    void updatingATemplateKeepsItsName() throws Exception {
        EC2Cloud cloud = new EC2Cloud(
                "ec2",
                true,
                null,
                "us-east-1",
                null,
                null,
                null,
                List.of(template("one"), template("two")),
                null,
                null);
        cloud.getTemplates().get(0).setName("kept");
        cloud.updateTemplate(template("renamed"), "one");
        assertThat(cloud.getTemplates().get(0).getName(), is("kept"));
        assertThat(cloud.getTemplates().get(0).getDescription(), is("renamed"));

        SlaveTemplate clash = template("again");
        clash.setName("two");
        assertThrows(Failure.class, () -> cloud.updateTemplate(clash, "renamed"));
        assertThat(cloud.getTemplates().stream().map(SlaveTemplate::getName).toList(), contains("kept", "two"));
    }

    private static SlaveTemplate template(String description, String name) {
        SlaveTemplate template = template(description);
        template.setName(name);
        return template;
    }

    private EC2Cloud cloud() {
        return (EC2Cloud) r.jenkins.getCloud("ec2-old");
    }

    private List<String> names() {
        return cloud().getTemplates().stream().map(SlaveTemplate::getName).toList();
    }

    static SlaveTemplate template(String description) {
        return new SlaveTemplate(
                "ami-" + description,
                EC2AbstractSlave.TEST_ZONE,
                null,
                "default",
                "/tmp/jenkins",
                InstanceType.M1_LARGE.toString(),
                false,
                "linux",
                Node.Mode.NORMAL,
                description,
                "",
                "",
                "",
                "1",
                "",
                null,
                EC2AbstractSlave.DEFAULT_JAVA_PATH,
                "",
                false,
                "subnet-123",
                null,
                "30",
                0,
                0,
                null,
                "",
                false,
                false,
                "",
                false,
                "",
                false,
                false,
                false,
                ConnectionStrategy.PRIVATE_DNS,
                -1,
                Collections.emptyList(),
                null,
                Tenancy.Default,
                EbsEncryptRootVolume.DEFAULT,
                EC2AbstractSlave.DEFAULT_METADATA_ENDPOINT_ENABLED,
                EC2AbstractSlave.DEFAULT_METADATA_TOKENS_REQUIRED,
                EC2AbstractSlave.DEFAULT_METADATA_HOPS_LIMIT,
                EC2AbstractSlave.DEFAULT_METADATA_SUPPORTED,
                EC2AbstractSlave.DEFAULT_ENCLAVE_ENABLED);
    }
}
