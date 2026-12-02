// Request fields that more than one component validates the same way, so neither depends on the other for them
import { z } from "zod";

export const startsAtSchema = z.iso
  .datetime({ offset: true })
  .transform((value: string) => new Date(value))
  .refine((date: Date) => date > new Date(), "must be in the future");

export const courtIdSchema = z.int32().positive();
