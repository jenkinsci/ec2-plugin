package hudson.plugins.ec2;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Util;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Gives the templates of a cloud names that are unique within it, for templates saved before templates had names.
 */
final class TemplateNames {

    static final String DEFAULT_NAME = "template";

    private static final String UNSAFE_CHARACTERS = "?*/\\%!@#$^&|<>[]:;";

    private TemplateNames() {}

    /**
     * Names the templates that have no name, and renames those whose name an earlier template has.
     * Templates are named in list order, after the names given explicitly, so the same configuration always gets
     * the same names.
     */
    static void assign(@NonNull List<? extends SlaveTemplate> templates) {
        Set<String> taken = new HashSet<>();
        List<SlaveTemplate> toName = new ArrayList<>();
        for (SlaveTemplate template : templates) {
            String name = template.getName();
            if (name == null || !name.equals(sanitize(name)) || !taken.add(name)) {
                toName.add(template);
            }
        }
        for (SlaveTemplate template : toName) {
            String given = sanitize(template.getName());
            String base = given != null ? given : generate(template);
            String name = base;
            for (int i = 2; !taken.add(name); i++) {
                name = base + "-" + i;
            }
            template.setName(name);
        }
    }

    /**
     * @return the template's description, else its AMI ID, made safe for a URL and for
     *     {@link jenkins.model.Jenkins#checkGoodName(String)}, else {@value #DEFAULT_NAME}
     */
    @NonNull
    static String generate(@NonNull SlaveTemplate template) {
        String name = sanitize(template.getDescription());
        if (name == null) {
            name = sanitize(template.getAmi());
        }
        return name == null ? DEFAULT_NAME : name;
    }

    @CheckForNull
    static String sanitize(@CheckForNull String value) {
        StringBuilder name = new StringBuilder();
        for (char c : Util.fixNull(value).toCharArray()) {
            name.append(Character.isISOControl(c) || UNSAFE_CHARACTERS.indexOf(c) >= 0 ? '-' : c);
        }
        String result = name.toString().trim();
        while (result.endsWith(".")) {
            result = result.substring(0, result.length() - 1).trim();
        }
        return Util.fixEmpty(result);
    }
}
