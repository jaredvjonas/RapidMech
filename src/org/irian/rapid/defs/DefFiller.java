package org.irian.rapid.defs;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.List;

/**
 * Puts back the fields RogueTech's 2026-11-09 "Major Def cleanup" dropped from its mechdefs and chassisdefs.
 * Gson leaves an absent number at 0, so without this every imported mech would lose its melee and DFA damage.
 * A field that is present in the source is never touched.
 * Fields that always held one value get that value. Fields that vary per mech keep the value of the current
 * def (the one already in ${fallbackRoot}); a mech with no current def gets the standard value for its tonnage.
 */
public class DefFiller {
    private static final List<String> DescriptionFields = List.of("Rarity", "Purchasable", "Manufacturer", "Model");
    private static final List<String> ChassisFields = List.of("BattleValue", "TurnRadius", "MeleeDamage",
            "MeleeInstability", "MeleeToHitModifier", "DFADamage", "DFAInstability", "DFAToHitModifier");

    /** @param current the def already deployed under this id, or null */
    public static void fillMech(JsonObject def, JsonObject current) {
        fillTags(def, "MechTags");
        copyMissing(object(def, "Description"), object(current, "Description"), DescriptionFields);
        setMissing(object(def, "Description"), "Purchasable", true);
        for (var location : array(def, "Locations")) {
            setMissing(location.getAsJsonObject(), "DamageLevel", "Functional");
        }
        fillComponents(array(def, "inventory"));
    }

    /** @param current the def already deployed under this id, or null */
    public static void fillChassis(JsonObject def, JsonObject current) {
        fillTags(def, "ChassisTags");
        copyMissing(object(def, "Description"), object(current, "Description"), DescriptionFields);
        setMissing(object(def, "Description"), "Purchasable", true);
        setMissing(object(def, "Description"), "Manufacturer", "");
        setMissing(object(def, "Description"), "Model", "");

        copyMissing(def, current, ChassisFields);
        int tonnage = def.has("Tonnage") ? Math.round(def.get("Tonnage").getAsFloat()) : 0;
        int melee = (tonnage + 1) / 2;
        setMissing(def, "TurnRadius", 90);
        setMissing(def, "MeleeDamage", melee);
        setMissing(def, "MeleeInstability", (melee + 1) / 2);
        setMissing(def, "DFADamage", tonnage);
        setMissing(def, "DFAInstability", melee);

        if (!def.has("CustomParts")) {
            def.add("CustomParts", new JsonObject());
        }
        var customParts = object(def, "CustomParts");
        if (customParts != null && !customParts.has("CustomParts")) {
            customParts.add("CustomParts", new JsonArray());
        }

        for (var element : array(def, "Locations")) {
            var location = element.getAsJsonObject();
            copyMissing(location, findLocation(current, location), List.of("Tonnage"));
            setMissing(location, "MaxRearArmor", -1);
        }
        fillComponents(array(def, "FixedEquipment"));
    }

    private static void fillTags(JsonObject def, String name) {
        var tags = object(def, name);
        if (tags != null && !tags.has("tagSetSourceFile")) {
            tags.addProperty("tagSetSourceFile", "");
        }
    }

    private static void fillComponents(JsonArray components) {
        for (var element : components) {
            var component = element.getAsJsonObject();
            var type = component.get("ComponentDefType");
            boolean weapon = type != null && !type.isJsonNull() && "Weapon".equals(type.getAsString());
            setMissing(component, "HardpointSlot", weapon ? 0 : -1);
            setMissing(component, "DamageLevel", "Functional");
        }
    }

    private static JsonObject findLocation(JsonObject current, JsonObject location) {
        for (var element : array(current, "Locations")) {
            var candidate = element.getAsJsonObject();
            if (candidate.has("Location") && candidate.get("Location").equals(location.get("Location"))) {
                return candidate;
            }
        }
        return null;
    }

    private static void copyMissing(JsonObject target, JsonObject current, List<String> fields) {
        if (target == null || current == null) {
            return;
        }
        for (var field : fields) {
            if (!target.has(field) && current.has(field)) {
                target.add(field, current.get(field));
            }
        }
    }

    private static void setMissing(JsonObject target, String field, Object value) {
        if (target == null || target.has(field)) {
            return;
        }
        if (value instanceof Number number) {
            target.addProperty(field, number);
        } else if (value instanceof Boolean bool) {
            target.addProperty(field, bool);
        } else {
            target.addProperty(field, value.toString());
        }
    }

    private static JsonObject object(JsonObject parent, String name) {
        JsonElement child = parent == null ? null : parent.get(name);
        return child != null && child.isJsonObject() ? child.getAsJsonObject() : null;
    }

    private static JsonArray array(JsonObject parent, String name) {
        JsonElement child = parent == null ? null : parent.get(name);
        return child != null && child.isJsonArray() ? child.getAsJsonArray() : new JsonArray();
    }
}
