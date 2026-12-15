package com.dia.ismdtoolbackend.service.snapshot;

import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.enums.SnapshotLinkType;
import com.dia.ismdtoolbackend.service.NkdSnapshotService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

/** The warm unit hands every target to the snapshot service with the prefetched NKD answers. */
@ExtendWith(MockitoExtension.class)
class NkdSnapshotOwnerWarmerTest {

    private static final String NKD_A = "https://slovník.gov.cz/agendový/104/pojem/adresní-místo";
    private static final String NKD_B = "https://slovník.gov.cz/agendový/104/pojem/stavba";

    @Mock private NkdSnapshotService nkdSnapshotService;
    @Mock private NkdLookup nkd;

    @InjectMocks private NkdSnapshotOwnerWarmer warmer;

    @Test
    void warmOwner_refreshesOrSeedsEveryTarget() {
        ConceptMetadataEntity owner = new ConceptMetadataEntity();
        owner.setId(1L);

        warmer.warmOwner(owner, List.of(
                new NkdSnapshotOwnerWarmer.Target(NKD_A, SnapshotLinkType.BROADER_CLASS.value()),
                new NkdSnapshotOwnerWarmer.Target(NKD_B, SnapshotLinkType.EXACT_MATCH.value())), nkd);

        verify(nkdSnapshotService).refreshOrSeedForWarming(owner, NKD_A, SnapshotLinkType.BROADER_CLASS.value(), nkd);
        verify(nkdSnapshotService).refreshOrSeedForWarming(owner, NKD_B, SnapshotLinkType.EXACT_MATCH.value(), nkd);
        verifyNoMoreInteractions(nkdSnapshotService);
    }
}
