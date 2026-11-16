import { describe, expect, it } from 'vitest';
import type { AdminSeat } from '../../api/admin';
import {
  batchIsValid,
  checkBatch,
  generateLabels,
  labelProblem,
  parseLabels,
  rowProblem,
} from './seatLabels';

function seat(label: string, active = true): AdminSeat {
  return { id: label.length, roomId: 1, label, hasPowerOutlet: false, nearWindow: false, active, version: 0 };
}

describe('seat labels', () => {
  it('follow the backend’s rule: 1 to 10 letters and digits, single hyphens between them', () => {
    expect(labelProblem('A12')).toBeNull();
    expect(labelProblem('PC-01')).toBeNull();
    expect(labelProblem(' a1 ')).toBeNull();
    expect(labelProblem('')).toBe('Enter a label.');
    expect(labelProblem('A--1')).toMatch(/single hyphens/);
    expect(labelProblem('A1-')).toMatch(/single hyphens/);
    expect(labelProblem('A_1')).toMatch(/single hyphens/);
    expect(labelProblem('ABCDEFGHIJK')).toBe('Use at most 10 characters.');
  });

  it('are read from a list, upper-cased, whatever separates them', () => {
    expect(parseLabels(' a1, a2;b1\n b2  ,, ')).toEqual(['A1', 'A2', 'B1', 'B2']);
  });

  it('are generated as a numbered row, padded when asked', () => {
    expect(generateLabels({ prefix: 'a', from: 1, to: 3, digits: 1 })).toEqual(['A1', 'A2', 'A3']);
    expect(generateLabels({ prefix: 'PC', from: 9, to: 11, digits: 2 })).toEqual(['PC09', 'PC10', 'PC11']);
    expect(generateLabels({ prefix: '', from: 1, to: 2, digits: 3 })).toEqual(['001', '002']);
  });

  it('refuse a row the server would: backwards, negative, or more than 200 seats', () => {
    expect(rowProblem({ prefix: 'A', from: 5, to: 1, digits: 1 })).toMatch(/not be smaller/);
    expect(rowProblem({ prefix: 'A', from: -1, to: 1, digits: 1 })).toMatch(/from 0 up/);
    expect(rowProblem({ prefix: 'A', from: 1, to: 201, digits: 1 })).toMatch(/at most 200/);
    expect(rowProblem({ prefix: 'A', from: 1, to: 200, digits: 1 })).toBeNull();
  });
});

describe('a batch of new seats', () => {
  const existing = [seat('A1'), seat('A2', false)];

  it('is valid when every label is new, distinct and well formed', () => {
    const check = checkBatch(['B1', 'b2'], existing);
    expect(check.labels).toEqual(['B1', 'B2']);
    expect(batchIsValid(check)).toBe(true);
  });

  it('finds labels listed twice, compared as the backend stores them', () => {
    expect(checkBatch(['B1', 'b1', 'B2'], existing).repeated).toEqual(['B1']);
  });

  it('finds labels the room already uses, retired seats included', () => {
    expect(checkBatch(['a2', 'A3'], existing).existing).toEqual(['A2']);
  });

  it('finds malformed labels, and more than 200 seats', () => {
    expect(checkBatch(['A--1'], existing).invalid).toEqual([
      { label: 'A--1', problem: expect.stringMatching(/hyphens/) as string },
    ]);
    const many = Array.from({ length: 201 }, (_, index) => `S${String(index)}`);
    expect(checkBatch(many, existing).tooMany).toBe(true);
    expect(batchIsValid(checkBatch([], existing))).toBe(false);
  });
});
