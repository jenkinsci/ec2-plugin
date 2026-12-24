package hudson.plugins.ec2;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import java.util.Collection;
import java.util.Set;
import jenkins.model.Jenkins;
import jenkins.model.Tab;
import jenkins.model.TransientActionFactory;

/**
 * The tab of a cloud's templates, the AMIs it launches agents from.
 */
public class TemplatesTab extends Tab {

    public TemplatesTab(EC2Cloud cloud) {
        super(cloud);
    }

    @Override
    public String getDisplayName() {
        return Messages.TemplatesTab_DisplayName();
    }

    @Override
    public String getIconFileName() {
        return "symbol-details";
    }

    @Override
    public String getUrlName() {
        return "templates";
    }

    @Extension
    public static final class Factory extends TransientActionFactory<EC2Cloud> {

        @Override
        public Class<EC2Cloud> type() {
            return EC2Cloud.class;
        }

        @NonNull
        @Override
        public Collection<? extends Tab> createFor(@NonNull EC2Cloud cloud) {
            if (!Jenkins.get().hasPermission(Jenkins.SYSTEM_READ)) {
                return Set.of();
            }
            return Set.of(new TemplatesTab(cloud));
        }
    }
}
