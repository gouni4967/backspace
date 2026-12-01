CREATE TABLE `dm_notification_settings` (
	`user_id` text NOT NULL,
	`dm_channel_id` text NOT NULL,
	`muted` integer DEFAULT 0 NOT NULL,
	`muted_until` integer,
	`updated_at` integer NOT NULL,
	PRIMARY KEY(`user_id`, `dm_channel_id`),
	FOREIGN KEY (`user_id`) REFERENCES `users`(`id`) ON UPDATE no action ON DELETE cascade,
	FOREIGN KEY (`dm_channel_id`) REFERENCES `dm_channels`(`id`) ON UPDATE no action ON DELETE cascade
);
--> statement-breakpoint
CREATE INDEX `idx_dm_notification_settings_user_id` ON `dm_notification_settings` (`user_id`);
--> statement-breakpoint
CREATE TABLE `push_devices` (
	`token` text PRIMARY KEY NOT NULL,
	`user_id` text NOT NULL,
	`platform` text DEFAULT 'android' NOT NULL,
	`device_id` text,
	`created_at` integer NOT NULL,
	`updated_at` integer NOT NULL,
	FOREIGN KEY (`user_id`) REFERENCES `users`(`id`) ON UPDATE no action ON DELETE cascade
);
--> statement-breakpoint
CREATE INDEX `idx_push_devices_user_id` ON `push_devices` (`user_id`);
--> statement-breakpoint
CREATE INDEX `idx_push_devices_user_device` ON `push_devices` (`user_id`,`device_id`);
