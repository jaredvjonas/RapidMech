package org.irian.rapid.commands.tasks;

import jakarta.xml.bind.annotation.XmlAttribute;
import org.irian.rapid.commands.TaskCmd;

/**
 * Adds a tag to every mech whose armor is at least minPercent of what its chassis can carry
 * (TKT-165). Run it after recalc-armor, which can still trim the armor.
 */
public class TagByArmor implements TaskCmd {
    @XmlAttribute
    public String tag;

    @XmlAttribute
    public double minPercent;

    /** Space-separated mech models to leave untagged, e.g. "berserker_BRZ-A3 berserker_BRZ-B3". */
    @XmlAttribute
    public String except;
}
