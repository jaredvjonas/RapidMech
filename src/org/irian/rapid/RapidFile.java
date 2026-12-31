package org.irian.rapid;

import com.google.gson.JsonObject;
import jakarta.xml.bind.JAXBContext;
import jakarta.xml.bind.JAXBException;
import jakarta.xml.bind.Unmarshaller;
import org.irian.rapid.commands.*;
import org.irian.rapid.commands.tasks.*;
import org.irian.rapid.commands.unsupported.UnsupportedItem;
import org.irian.rapid.defs.ChasisDef;
import org.irian.rapid.defs.MechDef;
import org.irian.rapid.defs.ReaderWriter;
import org.irian.rapid.defs.chassis.Equipment;
import org.irian.rapid.defs.chassis.Hardpoint;
import org.irian.rapid.defs.mech.Inventory;

import java.io.*;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class RapidFile {
    private final File _file;
    private final Map<String, String> variables = new HashMap<>();
    private final Map<String, ResourceList> resourceMap = new HashMap<>();
    private final Map<String, ResourceScanner> resourceCache = new HashMap<>();
    private final Map<String, TaskList> taskMap = new HashMap<>();
    private static final List<String> NonPortableEquipment = new ArrayList<>();
    private Map<String, File> _searchIndex = null; // lazily built filename -> File index under ${searchRoot}
    private Set<String> _installedHardpointDefs = null; // lazily built from ${btHome}: vanilla manifest, DLC bundles, mods
    private static final List<String> DlcBundles = List.of("heavymetal", "flashpoint", "urbanwarfare", "shadowhawkdlc");
    private static final Pattern HardpointDefId = Pattern.compile("hardpointdatadef_[A-Za-z0-9_]+");

    public RapidFile(File file) {
        this._file = file;
    }

    public void process() throws JAXBException, IOException {
        JAXBContext jc = JAXBContext.newInstance( RapidCmd.class );
        Unmarshaller unmarshaller = jc.createUnmarshaller();
        RapidCmd rapidCmd = (RapidCmd) unmarshaller.unmarshal(_file);

        System.out.printf("Processing %s\n", _file.getName());

        for (var dir : rapidCmd.dirList) {
            variables.put(dir.id, dir.path);
        }

        for (var list : rapidCmd.resourceLists) {
            resourceMap.put(list.id, list);
        }

        for (var item : rapidCmd.unsupported.list) {
            if (item instanceof UnsupportedItem) {
                NonPortableEquipment.add(((UnsupportedItem) item).item);
            }
        }

        for (var taskList : rapidCmd.tasks) {
            System.out.printf("Task-List ID=%s\n", taskList.id);
            taskMap.put(taskList.id, taskList);

            for (var task : taskList.taskItems) {
                if (task instanceof AddItem addItem) {
                    System.out.printf("add-inventory item=%s\n", addItem.item);
                }
                else if (task instanceof RemoveItem removeItem) {
                    System.out.printf("remove-inventory item=%s\n", removeItem.item);
                }
                else if (task instanceof SwapItem swapItem) {
                    System.out.printf("swap-inventory item=%s with=[%s]\n", swapItem.item, swapItem.with);
                }
                else if (task instanceof UpdateLocation updateLocation) {
                    System.out.printf("update-location location=%s property=[%s] value=[%s]\n", updateLocation.name, updateLocation.property, updateLocation.value);
                }
            }
        }

        for (var copy : rapidCmd.instructions) {
            System.out.print("copy...\n");

            System.out.printf("mechdef source=%s dest=%s tasks=%s\n", copy.mechDefCmd.source, copy.mechDefCmd.dest, copy.mechDefCmd.tasks);
            System.out.printf("chassisdef source=%s dest=%s tasks=%s\n", copy.chassisDefCmd.source, copy.chassisDefCmd.dest, copy.chassisDefCmd.tasks);

            var hardpointsMap = new HashMap<String, Hardpoints>();
            for (var list : copy.hardpoints) {
                hardpointsMap.put(list.id, list);
            }

            for (var mechCmd : copy.mechs) {
                System.out.printf("mech model=[%s]\n", mechCmd.model);

              try { // a malformed RT source def (null engine/structure, bad numbers, etc.) shouldn't kill the whole run
                var mech = loadMech(mechCmd, copy.chassisDefCmd, copy.mechDefCmd);
                processTaskList(mechCmd.taskList, mech, false); // process child elements

                TaskList mechTasks = taskMap.get(mechCmd.tasks); // process tasks attribute
                if (mechTasks != null) {
                    processTaskList(mechTasks.taskItems, mech, false);
                }

                System.out.printf("Processing %s\n", mech.chasisDef.Description.Id);
                for (var taskId : parseList(copy.chassisDefCmd.tasks)) {
                    TaskList chassisList = taskMap.get(taskId);
                    processTaskList(chassisList.taskItems, mech, true);
                }

                System.out.printf("Processing %s\n", mech.mechDef.Description.Id);
                for (var taskId : parseList(copy.mechDefCmd.tasks)) {
                    TaskList globalTasks = taskMap.get(taskId); // process tasks referenced by the <mechdef> element
                    processTaskList(globalTasks.taskItems, mech, false);
                }

                Hardpoints hardpoints = hardpointsMap.get(mechCmd.apply);
                if (hardpoints != null) {
                    processTaskList(hardpoints.tasks, mech, false);
                }

                // after the apply block, so these see every hardpoint the run will produce
                for (var taskId : parseList(copy.chassisDefCmd.postTasks)) {
                    TaskList postList = taskMap.get(taskId);
                    processTaskList(postList.taskItems, mech, true);
                }

                validateInventory(mech);
                validateModel(mech);
                saveMech(mech, copy.chassisDefCmd, copy.mechDefCmd);
              } catch (Exception e) {
                System.out.printf("SKIPPED model=[%s]: %s %s\n", mechCmd.model, e.getClass().getSimpleName(), e.getMessage());
              }
            }
        }

//        FilenameFilter fileFilter = (dir, name) -> name.startsWith(files.filter);
//        String[] fileList = srcDir.list(fileFilter);
//        if (fileList != null) {
//            for (var fileName : fileList) {
//                processFile(
//                        new File(srcDir, fileName),
//                        new File(targetDir, fileName),
//                        taskList);
//            }
//        }

    }

    private Mech loadMech(MechCmd mechCmd, ChassisDefCmd chassisDefCmd, MechDefCmd mechDefCmd) throws IOException {
        var mechDef = loadMechDef(mechCmd.model, mechDefCmd);
        var chassisDef = loadChassisDef(mechCmd.model, chassisDefCmd);

        return new Mech(mechCmd, mechDef, chassisDef);
    }

    private MechDef loadMechDef(String model, MechDefCmd mechDefCmd) throws IOException {
        String fileName = replaceProperty("mechdef_${model}.json", "model", model);
        File inputFile = resolveSource(mechDefCmd.source, fileName);
        if (inputFile == null) {
            System.out.printf("File not found: %s (declared source + searchRoot)\n", fileName);
            return null;
        }
        try (var stream = new FileInputStream(inputFile)) {
            return ReaderWriter.readMech(stream, loadCurrentDef("mech", fileName));
        } catch (IOException e) {
            System.out.printf("Error reading file: %s\n", inputFile);
        }
        return null;
    }

    private ChasisDef loadChassisDef(String model, ChassisDefCmd chassisDefCmd) throws IOException {
        String fileName = replaceProperty("chassisdef_${model}.json", "model", model);
        File inputFile = resolveSource(chassisDefCmd.source, fileName);
        if (inputFile == null) {
            System.out.printf("File not found: %s (declared source + searchRoot)\n", fileName);
            return null;
        }
        try (var stream = new FileInputStream(inputFile)) {
            return ReaderWriter.readChassis(stream, loadCurrentDef("chassis", fileName));
        } catch (IOException e) {
            System.out.printf("Error reading file: %s\n", inputFile);
        }
        return null;
    }

    // The def currently deployed under ${fallbackRoot}, used to fill fields the source no longer carries (see DefFiller).
    private JsonObject loadCurrentDef(String kind, String fileName) throws IOException {
        if (!variables.containsKey("fallbackRoot")) {
            return null;
        }
        File file = new File(buildPath("${fallbackRoot}/" + kind), fileName);
        if (!file.exists()) {
            System.out.printf("no current def for %s - standard values used for any field RT dropped\n", fileName);
            return null;
        }
        try (var stream = new FileInputStream(file)) {
            return ReaderWriter.readJson(stream);
        }
    }

    // Resolve a def file: try the declared <copy> source dir first, then fall back to a
    // filename lookup under ${searchRoot}. Handles RT moving mechs between eras / renaming
    // subfolders upstream; safe because def filenames are unique across the Eras tree.
    private File resolveSource(String source, String fileName) throws IOException {
        File srcDir = buildPath(source);
        if (srcDir != null) {
            File f = new File(srcDir, fileName);
            if (f.exists()) {
                return f;
            }
        }
        return findInSearchRoot(fileName);
    }

    private File findInSearchRoot(String fileName) throws IOException {
        if (_searchIndex == null) {
            _searchIndex = new HashMap<>();
            if (variables.containsKey("searchRoot")) {
                File root = buildPath("${searchRoot}");
                if (root != null) {
                    indexDefFiles(root, _searchIndex);
                    System.out.printf("searchRoot index built: %d def files\n", _searchIndex.size());
                }
            }
        }
        return _searchIndex.get(fileName);
    }

    private void indexDefFiles(File dir, Map<String, File> index) {
        File[] entries = dir.listFiles();
        if (entries == null) {
            return;
        }
        for (File entry : entries) {
            if (entry.isDirectory()) {
                indexDefFiles(entry, index);
            } else {
                String name = entry.getName();
                if (name.startsWith("mechdef_") || name.startsWith("chassisdef_")) {
                    index.putIfAbsent(name, entry);
                }
            }
        }
    }

    private void saveMech(Mech mech, ChassisDefCmd chassisDefCmd, MechDefCmd mechDefCmd) throws IOException {
        saveMechDef(mech.mechDef, mechDefCmd);
        saveChassisDef(mech.chasisDef, chassisDefCmd);
    }

    private void saveMechDef(MechDef def, MechDefCmd mechDefCmd) throws IOException {
        String fileName = def.Description.Id + ".json";
        File targetDir = buildPath(mechDefCmd.dest);
        File outputFile = new File(targetDir, fileName);
        try (var outStream = new FileOutputStream(outputFile)) {
            ReaderWriter.writeMech(def, outStream);
        } catch (FileNotFoundException e) {
            System.out.printf("File not found: %s\n", outputFile);
        } catch (IOException e) {
            System.out.printf("Error writing file: %s\n", outputFile);
        }
    }

    private void saveChassisDef(ChasisDef def, ChassisDefCmd chassisDefCmd) throws IOException {
        String fileName = def.Description.Id + ".json";
        File targetDir = buildPath(chassisDefCmd.dest);
        File outputFile = new File(targetDir, fileName);
        try (var outStream = new FileOutputStream(outputFile)) {
            ReaderWriter.writeChassis(def, outStream);
        } catch (FileNotFoundException e) {
            System.out.printf("File not found: %s\n", outputFile);
        } catch (IOException e) {
            System.out.printf("Error writing file: %s\n", outputFile);
        }
    }

    /**
     * Warns when a chassis names a model no installed content ships (TKT-142). The game would log
     * "ManifestEntry is null" for its hardpointdatadef and prefab, and the mech gets no model or weapon
     * mounts. Each model ships exactly one hardpointdatadef, so that id stands in for the model.
     * Skipped when ${btHome} isn't declared.
     */
    private void validateModel(Mech mech) throws IOException {
        var installed = installedHardpointDefs();
        if (installed.isEmpty()) {
            return;
        }
        var def = mech.chasisDef;
        if (!installed.contains(def.HardpointDataDefID)) {
            System.out.printf("WARNING: %s uses model [%s] but nothing installed ships %s - add a swap-prefab\n",
                    def.Description.Id, def.PrefabBase, def.HardpointDataDefID);
        }
    }

    private Set<String> installedHardpointDefs() throws IOException {
        if (_installedHardpointDefs != null) {
            return _installedHardpointDefs;
        }
        _installedHardpointDefs = new HashSet<>();
        if (!variables.containsKey("btHome")) {
            return _installedHardpointDefs;
        }
        File btHome = buildPath("${btHome}");
        File data = new File(btHome, "BattleTech_Data/StreamingAssets/data");

        // base game: listed in the manifest as id,type,path,...
        File manifest = new File(data, "VersionManifest.csv");
        if (manifest.exists()) {
            try (var reader = new BufferedReader(new FileReader(manifest))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    var parts = line.split(",", 3);
                    if (parts.length > 1 && parts[1].equals("HardpointDataDef")) {
                        _installedHardpointDefs.add(parts[0]);
                    }
                }
            }
        }

        // DLC: packed inside the content pack asset bundles, so pull the ids out of the raw bytes
        for (var bundle : DlcBundles) {
            File file = new File(data, "assetbundles/" + bundle);
            if (file.exists()) {
                scanBundleForHardpointDefs(file, _installedHardpointDefs);
            }
        }

        // mods (CAB packs, IrianTech itself, ...): one hardpointdatadef_<x>.json per model
        indexHardpointDefFiles(new File(btHome, "Mods"), _installedHardpointDefs);

        System.out.printf("installed model index built: %d hardpointdatadefs\n", _installedHardpointDefs.size());
        return _installedHardpointDefs;
    }

    private void scanBundleForHardpointDefs(File bundle, Set<String> ids) throws IOException {
        // the bundles run to hundreds of MB: stream in chunks, carrying a tail over so an id split
        // across a chunk boundary is still matched
        final int overlap = 128;
        var buffer = new byte[8 * 1024 * 1024];
        String carry = "";
        try (var in = new FileInputStream(bundle)) {
            int read;
            while ((read = in.read(buffer)) > 0) {
                String text = carry + new String(buffer, 0, read, java.nio.charset.StandardCharsets.ISO_8859_1);
                Matcher matcher = HardpointDefId.matcher(text);
                while (matcher.find()) {
                    ids.add(matcher.group());
                }
                carry = text.substring(Math.max(0, text.length() - overlap));
            }
        }
    }

    private void indexHardpointDefFiles(File dir, Set<String> ids) {
        File[] entries = dir.listFiles();
        if (entries == null) {
            return;
        }
        for (File entry : entries) {
            String name = entry.getName();
            if (entry.isDirectory()) {
                if (!name.startsWith(".")) { // skip ModTek's .modtek cache
                    indexHardpointDefFiles(entry, ids);
                }
            } else if (name.startsWith("hardpointdatadef_") && name.endsWith(".json")) {
                ids.add(name.substring(0, name.length() - ".json".length()));
            }
        }
    }

    private void validateInventory(Mech mech) {
        for (var item : mech.mechDef.inventory) {
            if (NonPortableEquipment.contains(item.ComponentDefID)) {
                System.out.printf("WARNING: %s contains incompatible component >> %s [%s]\n", mech.mechDef.Description.Id, item.ComponentDefID, item.ComponentDefType);
            }
        }
    }

    private void processTaskList(List<TaskCmd> tasks, Mech mech, boolean isChassis) {
        for (var task : tasks) {
            processTask(task, mech, isChassis);
        }
    }

    private void processTask(TaskCmd task, Mech mech, boolean isChassis) {
        if (task instanceof AddHardpoint) {
            addHardpoint((AddHardpoint) task, mech.chasisDef);
        }
        else if (task instanceof SetHardpoint) {
            setHardpoint((SetHardpoint) task, mech.chasisDef);
        }
        else if (task instanceof UpdateLocation) {
            updateLocation((UpdateLocation) task, mech.chasisDef);
        }
        else if (task instanceof SwapFixedEquipment) {
            swapFixedEquipment((SwapFixedEquipment) task, mech.chasisDef);
        }
        else if (task instanceof RemoveFixedEquipment) {
            removeFixedEquipment((RemoveFixedEquipment) task, mech.chasisDef);
        }
        else if (task instanceof MoveFixedEquipment) {
            moveFixedEquipment((MoveFixedEquipment) task, mech);
        }
        else if (task instanceof PromoteChassisDefault) {
            promoteChassisDefault((PromoteChassisDefault) task, mech.chasisDef);
        }
        else if (task instanceof ReplaceDetails) {
            replaceDetails((ReplaceDetails) task, mech.mechDef);
        }
        else if (task instanceof RemoveQuirk) {
            removeQuirk((RemoveQuirk) task, mech.chasisDef);
        }
        else if (task instanceof RemoveDeadDetails) {
            removeDeadDetails(mech);
        }
        else if (task instanceof SwapHardpoint) {
            swapHardpoint((SwapHardpoint) task, mech.chasisDef);
        }
        else if (task instanceof EnsureApHardpoints) {
            ensureApHardpoints((EnsureApHardpoints) task, mech.chasisDef);
        }
        else if (task instanceof OmnifyHardpoints) {
            omnifyHardpoints((OmnifyHardpoints) task, mech.chasisDef);
        }
        else if (task instanceof SwapPrefab) {
            swapPrefab((SwapPrefab) task, mech.chasisDef);
        }
        else if (task instanceof SetIcon) {
            setIcon((SetIcon) task, mech);
        }
        else if (task instanceof AddTag) {
            addTag((AddTag) task, mech.mechDef);
        }
        else if (task instanceof TagByArmor) {
            tagByArmor((TagByArmor) task, mech);
        }
        else if (task instanceof TagByRange) {
            tagByRange((TagByRange) task, mech.mechDef);
        }
        else if (task instanceof AddItem) {
            addItem((AddItem) task, mech.mechDef);
        }
        else if (task instanceof RemoveItem) {
            removeItem((RemoveItem) task, mech.mechDef);
        }
        else if (task instanceof MoveItem) {
            moveItem((MoveItem) task, mech.mechDef);
        }
        else if (task instanceof SwapItem) {
            swapItem((SwapItem) task, mech.mechDef);
        }
        else if (task instanceof RemoveEngine) {
            removeEngine((RemoveEngine) task, mech, isChassis);
        }
        else if (task instanceof RemoveGyro) {
            removeGyro((RemoveGyro) task, mech, isChassis);
        }
        else if (task instanceof RemoveEndoSteel) {
            removeEndoSteel((RemoveEndoSteel) task, mech, isChassis);
        }
        else if (task instanceof RecalcMovement) {
            mech.recalculateMovement();
        }
        else if (task instanceof RecalcTonnage) {
            mech.recalculateTonnage();
        }
        else if (task instanceof RecalcCost) {
            String apply = ((RecalcCost) task).apply;
            var resourceScanner = resourceCache.get(apply);
            if (resourceScanner == null) {
                var resource = resourceMap.get(apply);
                var files = buildResourceList(resource.getPaths());
                resourceScanner = new ResourceScanner(files);
                resourceCache.put(apply, resourceScanner);
            }

            mech.recalculateCost(resourceScanner);
        }
        else if (task instanceof RecalcArmor) {
            String apply = ((RecalcArmor) task).apply;
            mech.recalculateArmor(getResourceScanner(apply));
        }
        else if (task instanceof UpgradeArtemis) {
            upgradeArtemis((UpgradeArtemis) task, mech.mechDef);
        }
    }

    private ResourceScanner getResourceScanner(String apply) {
        var resourceScanner = resourceCache.get(apply);
        if (resourceScanner == null) {
            var resource = resourceMap.get(apply);
            var files = buildResourceList(resource.getPaths());
            resourceScanner = new ResourceScanner(files);
            resourceCache.put(apply, resourceScanner);
        }
        return resourceScanner;
    }

    /**
     * Converts base missile launchers that carry a Gear_Attachment_ArtemisIV into their dedicated
     * Artemis weapon variant (id + "_Artemis"). Only weapons actually targeted by an Artemis
     * attachment are touched, and only when the variant def exists, so unrelated launchers are
     * never affected. Clan weapons are skipped: this conversion has no Artemis-Clan ammo category,
     * so the Clan launcher keeps using its standard Clan ammo. The attachment itself is removed by
     * the accompanying remove-inventory task.
     */
    private void upgradeArtemis(UpgradeArtemis task, MechDef def) {
        ResourceScanner scanner = getResourceScanner(task.apply);
        for (var attachment : def.inventory) {
            if (!"Gear_Attachment_ArtemisIV".equals(attachment.ComponentDefID)) continue;
            String guid = attachment.TargetComponentGUID;
            if (guid == null) continue;

            for (var weapon : def.inventory) {
                if (!guid.equals(weapon.LocalGUID)) continue;

                if (weapon.ComponentDefID.contains("_Clan")) {
                    System.out.printf("upgrade-artemis: skipping Clan weapon %s (no Clan Artemis ammo category)\n", weapon.ComponentDefID);
                    continue;
                }

                String artemis = weapon.ComponentDefID + "_Artemis";
                if (scanner.scanDirectories(artemis + ".json") == null) {
                    System.out.printf("upgrade-artemis: no Artemis variant for %s - leaving base weapon\n", weapon.ComponentDefID);
                    continue;
                }

                System.out.printf("upgrade-artemis: %s -> %s\n", weapon.ComponentDefID, artemis);
                weapon.ComponentDefID = artemis;
                weapon.LocalGUID = null;
            }
        }
    }

    private void addHardpoint(AddHardpoint task, ChasisDef def) {
        var weaponMounts = task.weaponMounts.split(",");
        for (var location : def.Locations) {
            if (location.Location.equals(task.location)) {
                for (var weaponMount : weaponMounts) {
                    var hardpoint = new Hardpoint();
                    hardpoint.WeaponMountID = weaponMount.trim();
                    hardpoint.Omni = false;
                    location.Hardpoints.add(hardpoint);
                }
            }
        }
    }

    private void setHardpoint(SetHardpoint task, ChasisDef def) {
        var weaponMounts = task.weaponMounts.split(",");
        for (var location : def.Locations) {
            if (location.Location.equals(task.location)) {
                location.Hardpoints.clear(); // clear the list before insertion
                for (var weaponMount : weaponMounts) {
                    var hardpoint = new Hardpoint();
                    hardpoint.WeaponMountID = weaponMount.trim();
                    hardpoint.Omni = false;
                    location.Hardpoints.add(hardpoint);
                }
            }
        }
    }

    /**
     * Tops up AntiPersonnel hardpoints so AMS / support weapons have somewhere to go beyond the
     * single head mount most RT chassis ship with. Clan chassis get the full spread, IS chassis the
     * torso subset (both configurable on the task). Idempotent: a location that already has an AP
     * hardpoint is skipped, so repeated regens never stack duplicates.
     */
    private void ensureApHardpoints(EnsureApHardpoints task, ChasisDef def) {
        boolean clan = def.ChassisTags != null
                && def.ChassisTags.items != null
                && def.ChassisTags.items.contains("ClanMech");

        var wanted = (clan ? task.clanLocations : task.isLocations).split(",");

        for (var name : wanted) {
            var target = name.trim();
            if (target.isEmpty()) {
                continue;
            }

            for (var location : def.Locations) {
                if (!target.equals(location.Location)) {
                    continue;
                }

                if (location.Hardpoints == null) {
                    location.Hardpoints = new ArrayList<>();
                }

                boolean alreadyHasAp = location.Hardpoints.stream()
                        .anyMatch(h -> "AntiPersonnel".equals(h.WeaponMountID));
                if (alreadyHasAp) {
                    continue;
                }

                var hardpoint = new Hardpoint();
                hardpoint.WeaponMountID = "AntiPersonnel";
                hardpoint.Omni = false;
                location.Hardpoints.add(hardpoint);
            }
        }
    }

    /**
     * Converts typed weapon hardpoints into omni pods so the MechLab stops advertising mount types
     * the chassis never carries. Never adds or removes a hardpoint - weapon capacity is unchanged -
     * and skips anything already flagged Omni, so it is idempotent across regens.
     */
    private void omnifyHardpoints(OmnifyHardpoints task, ChasisDef def) {
        if (!task.requiresTag.isEmpty()) {
            boolean tagged = def.ChassisTags != null
                    && def.ChassisTags.items != null
                    && def.ChassisTags.items.contains(task.requiresTag);
            if (!tagged) {
                return;
            }
        }

        var wantedLocations = new HashSet<String>();
        for (var name : task.locations.split(",")) {
            var trimmed = name.trim();
            if (!trimmed.isEmpty()) {
                wantedLocations.add(trimmed);
            }
        }

        var wantedMounts = new HashSet<String>();
        for (var name : task.weaponMounts.split(",")) {
            var trimmed = name.trim();
            if (!trimmed.isEmpty()) {
                wantedMounts.add(trimmed);
            }
        }

        for (var location : def.Locations) {
            if (!wantedLocations.isEmpty() && !wantedLocations.contains(location.Location)) {
                continue;
            }
            if (location.Hardpoints == null) {
                continue;
            }

            for (var hardpoint : location.Hardpoints) {
                // null-safe: some RT source hardpoints have a null WeaponMountID
                if (!hardpoint.Omni && wantedMounts.contains(hardpoint.WeaponMountID)) {
                    hardpoint.Omni = true;
                }
            }
        }
    }

    /**
     * Re-points a chassis whose source model isn't installed at a stand-in model. The three model
     * fields always move together so the prefab and its weapon-mount layout stay matched.
     */
    private void swapPrefab(SwapPrefab task, ChasisDef def) {
        if (!task.base.equalsIgnoreCase(def.PrefabBase)) {
            return;
        }
        def.PrefabBase = task.with;
        def.HardpointDataDefID = "hardpointdatadef_" + task.with;
        def.PrefabIdentifier = task.identifier != null ? task.identifier : "chrprfmech_" + task.with + "base-001";
        System.out.printf("Swapped prefab %s -> %s for %s\n", task.base, task.with, def.Description.Id);
    }

    private void addTag(AddTag task, MechDef def) {
        if (def != null && !def.MechTags.items.contains(task.tag)) {
            def.MechTags.items.add(task.tag);
        }
    }

    private void tagByArmor(TagByArmor task, Mech mech) {
        if (mech.mechDef == null || mech.chasisDef == null) {
            return;
        }
        if (isExcepted(mech.mechDef, task.except)) {
            return;
        }
        int max = 0;
        for (var location : mech.chasisDef.Locations) {
            max += Math.max(0, location.MaxArmor) + Math.max(0, location.MaxRearArmor); // -1 = no rear armor
        }
        if (max > 0 && mech.mechDef.armorValue() * 100.0 >= task.minPercent * max
                && !mech.mechDef.MechTags.items.contains(task.tag)) {
            mech.mechDef.MechTags.items.add(task.tag);
        }
    }

    private static boolean isExcepted(MechDef def, String except) {
        String model = def.Description.Id.replaceFirst("^mechdef_", "");
        return except != null && List.of(except.trim().split("\\s+")).contains(model);
    }

    private void tagByRange(TagByRange task, MechDef def) {
        if (def == null) {
            return;
        }
        def.MechTags.items.removeIf(tag -> tag.startsWith("unit_range_"));
        if (isExcepted(def, task.except)) {
            return;
        }
        double weighted = 0;
        double total = 0;
        for (var item : def.inventory) {
            if (!"Weapon".equals(item.ComponentDefType) || item.ComponentDefID.contains("AMS")) { // AMS shoots missiles, not mechs
                continue;
            }
            WeaponStats weapon = weaponStats.computeIfAbsent(item.ComponentDefID, id -> readWeaponStats(id, getResourceScanner(task.apply)));
            weighted += weapon.damage * weapon.maxRange;
            total += weapon.damage;
        }
        if (total <= 0) {
            return;
        }
        double range = weighted / total;
        def.MechTags.items.add(range <= task.shortMax ? "unit_range_short"
                : range <= task.mediumMax ? "unit_range_medium" : "unit_range_long");
    }

    /** damage = one full trigger pull */
    private record WeaponStats(double damage, double maxRange) {}

    private final Map<String, WeaponStats> weaponStats = new HashMap<>();

    private static WeaponStats readWeaponStats(String id, ResourceScanner scanner) {
        File file = scanner.scanDirectories(id + ".json");
        if (file != null) {
            try (var reader = new FileReader(file, java.nio.charset.StandardCharsets.UTF_8)) {
                var json = new com.google.gson.Gson().fromJson(reader, com.google.gson.JsonObject.class);
                return new WeaponStats(number(json, "Damage") * Math.max(1, number(json, "ShotsWhenFired")), number(json, "MaxRange"));
            } catch (IOException | RuntimeException e) {
                System.out.printf("WARNING: tag-by-range cannot read %s: %s\n", file, e.getMessage());
            }
        }
        return new WeaponStats(0, 0);
    }

    private static double number(com.google.gson.JsonObject json, String name) {
        var value = json.get(name);
        return value == null || value.isJsonNull() ? 0 : value.getAsDouble();
    }

    private void setIcon(SetIcon task, Mech mech) {
        if (mech.chasisDef != null) {
            mech.chasisDef.Description.Icon = task.icon;
        }
        if (mech.mechDef != null) {
            mech.mechDef.Description.Icon = task.icon;
        }
    }

    private void swapHardpoint(SwapHardpoint task, ChasisDef def) {
        for (var location : def.Locations) {
            for (var hardpoint : location.Hardpoints) {
                if (task.weaponMount.equals(hardpoint.WeaponMountID)) { // null-safe: some RT source hardpoints have a null WeaponMountID
                    hardpoint.WeaponMountID = task.with;
                }
            }
        }
    }

    private void swapFixedEquipment(SwapFixedEquipment task, ChasisDef def) {
        for (var equipment : def.FixedEquipment) {
            if (equipment.ComponentDefID.equals(task.item)) {
                equipment.ComponentDefID = task.with;
            }
        }
    }

    private void removeFixedEquipment(RemoveFixedEquipment task, ChasisDef def) {
        def.FixedEquipment.removeIf(item -> item.ComponentDefID.equals(task.item));
    }

    private void promoteChassisDefault(PromoteChassisDefault task, ChasisDef def) {
        if (def.SourceChassisDefaults == null) {
            return;
        }
        if (def.FixedEquipment == null) {
            def.FixedEquipment = new ArrayList<>();
        }
        for (var group : def.SourceChassisDefaults) {
            if (group.Defaults == null) continue;
            for (var entry : group.Defaults) {
                if (!task.item.equals(entry.DefID)) continue;
                // a multi-category part can appear under several CategoryIDs - promote it once per location
                boolean present = def.FixedEquipment.stream().anyMatch(e ->
                        entry.DefID.equals(e.ComponentDefID) && entry.Location.equals(e.MountedLocation));
                if (present) continue;

                Equipment equipment = new Equipment();
                equipment.MountedLocation = entry.Location;
                equipment.ComponentDefID = entry.DefID;
                equipment.ComponentDefType = entry.Type != null ? entry.Type : "Upgrade";
                equipment.HardpointSlot = -1;
                equipment.DamageLevel = "Functional";
                def.FixedEquipment.add(equipment);
                System.out.printf("Promoted chassis default %s to FixedEquipment at %s\n", entry.DefID, entry.Location);
            }
        }
    }

    private void moveFixedEquipment(MoveFixedEquipment task, Mech mech) {
        // Find all matching items in chassis FixedEquipment
        List<Equipment> matches = new ArrayList<>();
        for (var equipment : mech.chasisDef.FixedEquipment) {
            if (equipment.ComponentDefID.equals(task.item)) {
                matches.add(equipment);
                if (!task.all) {
                    break;  // only find first match if all=false
                }
            }
        }

        if (matches.isEmpty()) {
            System.out.printf("WARNING: move-fixedEquipment - item not found in FixedEquipment: %s\n", task.item);
            return;
        }

        // Move each matching item
        for (var found : matches) {
            // Remove from chassis FixedEquipment
            mech.chasisDef.FixedEquipment.remove(found);

            // Add to mech inventory with the replacement item
            Inventory inventoryItem = new Inventory();
            inventoryItem.MountedLocation = found.MountedLocation;
            inventoryItem.ComponentDefID = task.with;
            inventoryItem.ComponentDefType = (task.itemType != null) ? task.itemType : found.ComponentDefType;
            inventoryItem.HardpointSlot = found.HardpointSlot;
            inventoryItem.DamageLevel = "Functional";
            mech.mechDef.inventory.add(inventoryItem);

            System.out.printf("Moved %s from FixedEquipment to inventory as %s at %s\n",
                    task.item, task.with, found.MountedLocation);
        }
    }

    private void removeEngine(RemoveEngine task, Mech mech, boolean isChassis) {
        var engineName = "Gear_EngineCore_" + mech.engineRating;
        if (isChassis) {
            List<Equipment> equipmentList = mech.chasisDef.FixedEquipment;
            equipmentList.removeIf(item -> item.ComponentDefID.equals(engineName));
            equipmentList.removeIf(item -> item.ComponentDefID.equals("Gear_Engine_Light"));
            equipmentList.removeIf(item -> item.ComponentDefID.equals("Gear_Engine_XL"));
            equipmentList.removeIf(item -> item.ComponentDefID.equals("Gear_Engine_XL_Clan"));
            equipmentList.removeIf(item -> item.ComponentDefID.equals("Gear_Engine_XXL"));
        }
        else {
            List<Inventory> inventory = mech.mechDef.inventory;
            inventory.removeIf(item -> item.ComponentDefID.equals(engineName));
            inventory.removeIf(item -> item.ComponentDefID.equals("Gear_Engine_Light"));
            inventory.removeIf(item -> item.ComponentDefID.equals("Gear_Engine_XL"));
            inventory.removeIf(item -> item.ComponentDefID.equals("Gear_Engine_XL_Clan"));
            inventory.removeIf(item -> item.ComponentDefID.equals("Gear_Engine_XXL"));
        }
    }

    private void removeGyro(RemoveGyro task, Mech mech, boolean isChassis) {
        if (isChassis) {
            List<Equipment> equipmentList = mech.chasisDef.FixedEquipment;
            equipmentList.removeIf(item -> item.ComponentDefID.equals("Gear_Gyro_XL"));
            equipmentList.removeIf(item -> item.ComponentDefID.equals("Gear_Gyro_HeavyDuty"));
            equipmentList.removeIf(item -> item.ComponentDefID.equals("Gear_Gyro_Omnimech"));
        }
        else {
            List<Inventory> inventory = mech.mechDef.inventory;
            inventory.removeIf(item -> item.ComponentDefID.equals("Gear_Gyro_XL"));
            inventory.removeIf(item -> item.ComponentDefID.equals("Gear_Gyro_HeavyDuty"));
            inventory.removeIf(item -> item.ComponentDefID.equals("Gear_Gyro_Omnimech"));
        }
    }

    private void removeEndoSteel(RemoveEndoSteel task, Mech mech, boolean isChassis) {
        if (isChassis) {
            List<Equipment> equipmentList = mech.chasisDef.FixedEquipment;
            equipmentList.removeIf(item -> item.ComponentDefID.equals("Gear_Structure_EndoSteel"));
            equipmentList.removeIf(item -> item.ComponentDefID.equals("Gear_Structure_EndoSteel_Clan"));
        }
        else {
            List<Inventory> inventory = mech.mechDef.inventory;
            inventory.removeIf(item -> item.ComponentDefID.equals("Gear_Structure_EndoSteel"));
            inventory.removeIf(item -> item.ComponentDefID.equals("Gear_Structure_EndoSteel_Clan"));
        }
    }

    private void replaceDetails(ReplaceDetails task, MechDef def) {
        if (def == null || def.Description == null || def.Description.Details == null) return;
        var details = def.Description.Details;
        if (!details.contains(task.find)) {
            // The passage is sourced from RogueTech; if an upstream sync reworded it the edit would
            // silently stop applying and the stale weapon name would come back. Say so instead.
            System.out.printf("WARNING: %s replace-details found no match for >> %s\n", def.Description.Id, task.find);
            return;
        }
        def.Description.Details = details.replace(task.find, task.with == null ? "" : task.with);
    }

    private void removeQuirk(RemoveQuirk task, ChasisDef def) {
        def.FixedEquipment.removeIf(item -> item.ComponentDefID.startsWith("Quirk_"));
    }

    private static final Pattern DeadDetails = Pattern.compile(
        "\\s*(?:<b>)?<color=#[0-9a-fA-F]{6}>(?:Quirk|Drop Cost Multiplier|Arm Actuator Limits?): [^<]*</color>(?:</b>)?");

    private void removeDeadDetails(Mech mech) {
        if (mech.mechDef != null && mech.mechDef.Description != null && mech.mechDef.Description.Details != null) {
            mech.mechDef.Description.Details = DeadDetails.matcher(mech.mechDef.Description.Details).replaceAll("");
        }
        if (mech.chasisDef != null && mech.chasisDef.Description != null && mech.chasisDef.Description.Details != null) {
            mech.chasisDef.Description.Details = DeadDetails.matcher(mech.chasisDef.Description.Details).replaceAll("");
        }
        // a few chassis carry the same lines in their second text
        if (mech.chasisDef != null && mech.chasisDef.YangsThoughts != null) {
            mech.chasisDef.YangsThoughts = DeadDetails.matcher(mech.chasisDef.YangsThoughts).replaceAll("");
        }
    }

    private void swapItem(SwapItem task, MechDef def) {
        List<String> attachments = new ArrayList<>();

        for (var item : def.inventory) {
            if (item.ComponentDefID.equals(task.item)) {
                if (task.whenAttachment != null && item.LocalGUID != null) {
                    // find attachment
                    var temp = def.findAttachment(item.LocalGUID);
                    if (temp.ComponentDefID.equals(task.whenAttachment)) {
                        item.LocalGUID = null; // erase the GUID
                        attachments.add(temp.TargetComponentGUID); // save attachment for deletion
                        // and swap items...
                    } else {
                        continue; // skip this task
                    }
                }

                // swap the component
                item.ComponentDefID = task.with;
                if (task.itemType != null) {
                    item.ComponentDefType = task.itemType;
                }
            }
        }

        if (!attachments.isEmpty()) {
            for (var attachment : attachments) {
                def.inventory.removeIf(item -> attachment.equals(item.TargetComponentGUID));
            }
        }
    }

    private void removeItem(RemoveItem task, MechDef def) {
        def.inventory.removeIf(item -> item.ComponentDefID.equals(task.item));
    }

    private void moveItem(MoveItem task, MechDef def) {
        boolean found = false;
        for (var item : def.inventory) {
            if (item.ComponentDefID.equals(task.item)) {
                item.MountedLocation = task.location;
                found = true;
            }
        }
        if (!found) {
            System.out.printf("move-inventory: item not found in inventory: %s\n", task.item);
        }
    }

    /**
     *       "MountedLocation": "RightLeg",
     *       "ComponentDefID": "Gear_JumpJet_Heavy",
     *       "ComponentDefType": "JumpJet",
     *       "HardpointSlot": -1,
     *       "DamageLevel": "Functional"
     */
    private void addItem(AddItem task, MechDef def) {
        Inventory inventoryItem = new Inventory();
        inventoryItem.MountedLocation = task.location;
        inventoryItem.ComponentDefID = task.item;
        inventoryItem.ComponentDefType = task.itemType;
        inventoryItem.HardpointSlot = task.hardpointSlot;
        inventoryItem.DamageLevel = "Functional";
        def.inventory.add(inventoryItem);
    }

    private void updateLocation(UpdateLocation task, ChasisDef def) {
        try {
            for (var item : def.Locations) {
                if (item.Location.equals(task.name)) {
                    Field field = item.getClass().getField(task.property);
                    Object data = ConvertType(field.getType(), task.value);
                    field.set(item, data);
                }
            }
        } catch (NoSuchFieldException e) {
            System.out.printf("updateLocation::Property Not Found %s\n", task.property);
        } catch (IllegalAccessException e) {
            System.out.printf("updateLocation::IllegalAccessException %s\n", task.property);
        }
    }

    private Object ConvertType(Class<?> type, String value) {
        if (type == int.class || type == Integer.class) {
            return Integer.parseInt(value);
        }
        else if (type == long.class || type == Long.class) {
            return Long.parseLong(value);
        }
        else if (type == float.class || type == Float.class) {
            return Float.parseFloat(value);
        }
        else if (type == boolean.class || type == Boolean.class) {
            return Boolean.parseBoolean(value);
        }

        return value;
    }

    private List<File> buildResourceList(List<String> paths) {
        var resourceList = new ArrayList<File>();
        for (var path : paths) {
            try {
                var f = buildPath(path);
                if (f != null) {
                    resourceList.add(f);
                }
            } catch (IOException e) {
                System.out.printf("Error processing directory path %s", path);
            }
        }
        return resourceList;
    }

    /**
     * C:\Program Files (x86)\Steam\steamapps\common\BATTLETECH\mods\RT-Mechs\ClanInvasion3061\chassis
     * C:\Program Files (x86)\Steam\steamapps\common\BATTLETECH\mods\RT-Mechs\ClanInvasion3061\mech
     */
    private File buildPath(String relativePath) throws IOException {
        var path = Path.of(replaceVariable(relativePath));
//        System.out.printf("   path [%s]\n", path);
        File directory = path.toFile().getCanonicalFile();
//        System.out.printf("   directory [%s]\n", directory);
        if (!directory.exists()) {
            System.out.printf("   Directory [%s] does not exist!!!\n", directory);
            return null;
        }
        return directory;
    }

    private String replaceVariable(String s) {
        var updatedString = new StringBuilder(s);
        Pattern pattern = Pattern.compile("\\$\\{[^}]+}");
        Matcher matcher = pattern.matcher(s);
        if (matcher.find()) {
            String varName = s.substring(matcher.start() + 2, matcher.end() - 1);
            updatedString.replace(matcher.start(), matcher.end(), variables.get(varName));
        }
        return updatedString.toString();
    }

    private String replaceProperty(String s, String property, String value) {
        var updatedString = new StringBuilder(s);
        Pattern pattern = Pattern.compile("\\$\\{[^}]+}");
        Matcher matcher = pattern.matcher(s);
        if (matcher.find()) {
            String varName = s.substring(matcher.start() + 2, matcher.end() - 1);
            if (varName.equals(property)) {
                updatedString.replace(matcher.start(), matcher.end(), value);
            }
        }
        return updatedString.toString();
    }

    private static List<String> parseList(String arguments) {
        if (arguments == null || arguments.isBlank()) { // optional attributes (postTasks) arrive null
            return List.of();
        }
        String[] split = arguments.split("\\s*,\\s*");
        return List.of(split);
    }
}
