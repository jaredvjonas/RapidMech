package org.irian.rapid.commands.tasks;

import org.irian.rapid.commands.TaskCmd;

/**
 * Drops the lines RogueTech appends to every mech description for systems IrianTech does not have:
 * "Quirk: ...", "Drop Cost Multiplier: ..." and "Arm Actuator Limit(s): ...". Applies to the mechdef
 * and the chassisdef. IrTechCore adds the tech level line when the game loads the mech.
 */
public class RemoveDeadDetails implements TaskCmd {
}
