package com.zeyu.rayneo.amapbridge;

public final class NavigationStartContractTest {
    private static int checks;

    private static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        NavigationStartContract.Point origin = new NavigationStartContract.Point(31.1, 121.2, "当前位置");
        NavigationStartContract.Point destination = new NavigationStartContract.Point(31.2, 121.3, "目的地");
        NavigationStartContract contract = new NavigationStartContract("epoch:7", "motorbike", origin, destination, "{\"avoid\":1}");
        check(contract.valid(), "valid native start must contain origin and destination");
        check("ride".equals(contract.mode), "motorbike must normalize to ride");
        check(contract.origin.lat == 31.1 && contract.destination.lon == 121.3, "coordinates were changed");
        check("{\"avoid\":1}".equals(contract.extra), "AMap extra route options must be retained");
        check(contract.routePolicy != null, "native start must carry a structured route policy");
        check("native_key_replan".equals(contract.planner), "planner must be native key replan");
        check(NavigationStartContract.isPlanningField("origin"), "origin is a planning field");
        check(NavigationStartContract.isPlanningField("destination"), "destination is a planning field");
        check(NavigationStartContract.isPlanningField("mode"), "mode is a planning field");
        check(NavigationStartContract.isPlanningField("routePolicy"), "routePolicy is a planning field");
        check(!NavigationStartContract.isPlanningField("icon"), "icon is a display frame, not Key input");
        check(!NavigationStartContract.isPlanningField("distance"), "distance is a display frame, not Key input");
        check(!NavigationStartContract.isPlanningField("turn"), "turn is a display frame, not Key input");
        check("drive".equals(NavigationStartContract.normalizeMode("car")), "car must normalize to drive");
        check("walk".equals(NavigationStartContract.normalizeMode("walking")), "walking must normalize to walk");
        check(NavigationStartContract.routeNumber("epoch:7") == 7, "wire route must be numeric sequence");
        boolean invalidRoute = false;
        try { NavigationStartContract.routeNumber("epoch"); } catch (IllegalArgumentException expected) { invalidRoute = true; }
        check(invalidRoute, "malformed route must be rejected");
        check(!new NavigationStartContract("epoch:7", "drive", null, destination, "").valid(), "missing origin must be rejected");
        check(!new NavigationStartContract("epoch:7", "drive", origin,
            new NavigationStartContract.Point(95, 121.3, "bad"), "").valid(), "invalid destination must be rejected");
        check(!NavigationStartGate.canStart(null), "missing native start must not open a session");
        check(!NavigationStartGate.canStart(new NavigationStartContract("epoch:8", "drive", null, destination, "")),
            "synthetic empty start must not open a session");
        for (String mode : new String[]{"drive", "car", "driving", ""}) {
            NavigationStartContract blocked = new NavigationStartContract("e:1", mode, origin, destination, "");
            check(!NavigationStartGate.canStart(blocked) && !NavigationStartGate.canUpdate(true, blocked), "drive blocked");
        }
        check(NavigationStartGate.canStart(new NavigationStartContract("e:1", "walk", origin, destination, "")), "walk allowed");
        check(NavigationStartGate.canStart(contract), "real native start opens a session");
        check(!NavigationStartGate.canUpdate(true, null), "frame must not update without a real start");
        check(NavigationStartGate.canUpdate(true, contract), "frame may update after a real start");
        System.out.println("PASS NavigationStartContract: " + checks + " assertions");
    }
}
