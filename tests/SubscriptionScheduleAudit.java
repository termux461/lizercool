package space.lizercool.vpn;

public final class SubscriptionScheduleAudit {
    private static void expect(SubscriptionSchedule schedule, long now, long delay) {
        if (schedule.delay(now) != delay) {
            throw new AssertionError("Expected " + delay + ", got " + schedule.delay(now));
        }
    }

    public static void main(String[] args) {
        long now = 123_000;
        var schedule = new SubscriptionSchedule();
        expect(schedule, now, 0);
        schedule.succeeded(now, now + 1_000_000, 0.5);
        expect(schedule, now, 600_000);
        schedule.succeeded(now, now + 1_000_000, 0);
        expect(schedule, now, 480_000);
        schedule.succeeded(now, now + 1_000_000, 1);
        expect(schedule, now, 720_000);
        schedule.succeeded(now, now + 120_000, 1);
        expect(schedule, now, 60_000);
        schedule.shorten(now + 110_000);
        expect(schedule, now + 10_000, 40_000);
        schedule.shorten(now + 40_000);
        expect(schedule, now + 10_000, 20_000);
        schedule.shorten(now + 120_000);
        expect(schedule, now + 30_000, 0);
        schedule.succeeded(now, now + 70_000, 0);
        expect(schedule, now, 30_000);
        expect(schedule, now + 29_999, 1);
        expect(schedule, now + 30_000, 0);

        for (long delay : new long[]{5_000, 10_000, 20_000, 40_000, 80_000, 160_000, 320_000, 640_000, 900_000}) {
            schedule.failed(now, 0.5);
            expect(schedule, now, delay);
        }
        schedule.failed(now, 1);
        expect(schedule, now, 900_000);
        schedule.failed(now, 0);
        expect(schedule, now, 720_000);
        schedule.succeeded(now, now + 120_000, 0.5);
        schedule.failed(now, 0);
        expect(schedule, now, 4_000);
        schedule.failed(now, 1);
        expect(schedule, now, 12_000);
        schedule.reset();
        expect(schedule, now, 0);
        schedule.failed(now, 0.5);
        expect(schedule, now, 5_000);
        System.out.println("Subscription schedule audit passed.");
    }
}
