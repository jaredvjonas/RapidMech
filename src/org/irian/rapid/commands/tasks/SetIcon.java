package org.irian.rapid.commands.tasks;

import jakarta.xml.bind.annotation.XmlAttribute;
import org.irian.rapid.commands.TaskCmd;

/**
 * Sets the portrait on both the chassis and the mech (TKT-158), for mechs whose RT source borrows
 * another mech's portrait. The image itself is hand-deployed to IrianTech/battleMech/portrait.
 */
public class SetIcon implements TaskCmd {
    /** Sprite id, i.e. the portrait's file name without .dds. */
    @XmlAttribute
    public String icon;
}
