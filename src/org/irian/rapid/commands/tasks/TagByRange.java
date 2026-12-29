package org.irian.rapid.commands.tasks;

import jakarta.xml.bind.annotation.XmlAttribute;
import org.irian.rapid.commands.TaskCmd;

/**
 * Tags a mech unit_range_short, unit_range_medium or unit_range_long (TKT-144), by the average maximum
 * range of its weapons, weighted by damage. Replaces any range tag the source had. A mech without
 * damaging weapons gets none. Run it after everything that changes weapons.
 */
public class TagByRange implements TaskCmd {
    /** resource-list that holds the weapon defs */
    @XmlAttribute
    public String apply;

    /** Highest average range that still counts as short. */
    @XmlAttribute
    public double shortMax;

    /** Highest average range that still counts as medium. */
    @XmlAttribute
    public double mediumMax;

    /** Space-separated mech models to leave untagged. */
    @XmlAttribute
    public String except;
}
