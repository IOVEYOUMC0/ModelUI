package lab.modelui;

import java.util.List;
import java.util.Set;

/** Permission-aware root completion and grouped help without a running server. */
public final class CommandRouterTest {
    private static int checks;

    public static void main(String[] args) {
        Set<String> visitorPermissions = Set.of(ModelUIPermissions.PREVIEW);
        List<String> root = ModelUICommand.rootNames(visitorPermissions::contains);
        check(root.contains("dialog") && root.contains("camera") && root.contains("help"), "public commands");
        check(!root.contains("world") && !root.contains("reload") && !root.contains("convert"),
            "restricted commands hidden");
        List<String> adminOnly = ModelUICommand.rootNames(Set.of(ModelUIPermissions.RELOAD)::contains);
        check(adminOnly.equals(List.of("reload", "convert", "help")), "admin does not need preview permission");

        Set<String> staffPermissions = Set.of(ModelUIPermissions.PREVIEW, ModelUIPermissions.WORLD,
            ModelUIPermissions.WORLD_CLEAR_ALL, ModelUIPermissions.RELOAD);
        List<String> all = ModelUICommand.rootNames(staffPermissions::contains);
        check(all.contains("world") && all.contains("reload") && all.contains("convert"), "admin commands visible");
        check(all.indexOf("world") < all.indexOf("list") && all.indexOf("list") < all.indexOf("reload"),
            "stable grouped order");
        System.out.println("Command router: " + checks + " checks");
    }

    private static void check(boolean value, String label) {
        if (!value) throw new AssertionError(label);
        ++checks;
    }
}
