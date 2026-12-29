package org.irian.rapid.commands.tasks;

import jakarta.xml.bind.annotation.XmlAttribute;
import org.irian.rapid.commands.TaskCmd;

/**
 * Adds a tag to the mech's MechTags if it is missing (TKT-161), e.g. unit_clan on a "(C)" Clan refit
 * that RT left untagged.
 */
public class AddTag implements TaskCmd {
    @XmlAttribute
    public String tag;
}
