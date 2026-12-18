package com.dia.ismdtoolbackend.service.impl;

import com.dia.ismdtoolbackend.audit.DeleteAuditWriter;
import com.dia.ismdtoolbackend.entity.CommentEntity;
import com.dia.ismdtoolbackend.entity.ConceptMetadataEntity;
import com.dia.ismdtoolbackend.entity.OntologyMetadataEntity;
import com.dia.ismdtoolbackend.exception.CommentException;
import com.dia.ismdtoolbackend.exception.CommentNotFoundException;
import com.dia.ismdtoolbackend.exception.ConceptNotFoundException;
import com.dia.ismdtoolbackend.exception.OntologyNotFoundException;
import com.dia.ismdtoolbackend.mapper.CommentMapper;
import com.dia.ismdtoolbackend.models.CommentCreateModel;
import com.dia.ismdtoolbackend.models.CommentModel;
import com.dia.ismdtoolbackend.repository.CommentRepository;
import com.dia.ismdtoolbackend.repository.ConceptMetadataRepository;
import com.dia.ismdtoolbackend.repository.OntologyMetadataRepository;
import com.dia.ismdtoolbackend.service.CommentService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

@Service
@RequiredArgsConstructor
@Slf4j
public class CommentServiceImpl implements CommentService {

    /** Width of {@code comments.comment}; Postgres counts characters, so the check counts code points. */
    public static final int MAX_COMMENT_LENGTH = 255;

    private final CommentMapper commentMapper;
    private final CommentRepository commentRepository;
    private final OntologyMetadataRepository ontologyMetadataRepository;
    private final ConceptMetadataRepository conceptMetadataRepository;
    private final DeleteAuditWriter deleteAuditWriter;

    @Override
    @Transactional
    public CommentModel postComment(CommentCreateModel commentCreateModel, String userId) {
        log.info("Creating comment for ontology: {}, concept: {}",
                commentCreateModel.getOntologyIRI(), commentCreateModel.getConceptIRI());

        validateInput(commentCreateModel, userId);

        var commentEntity = commentMapper.toEntity(commentCreateModel, userId, LocalDateTime.now());

        // Linked by the metadata row's id, so the comment goes with its vocabulary or concept. An IRI with
        // no row (an NKD concept has none) is not found: such a comment would have nothing to go with.
        boolean hasOntologyIRI = commentCreateModel.getOntologyIRI() != null && !commentCreateModel.getOntologyIRI().isEmpty();
        if (hasOntologyIRI) {
            OntologyMetadataEntity ontology = ontologyMetadataRepository.findByGraphName(commentCreateModel.getOntologyIRI())
                    .orElseThrow(() -> new OntologyNotFoundException(
                            "Slovník s IRI " + commentCreateModel.getOntologyIRI() + " nebyl nalezen."));
            commentEntity.setOntologyMetadata(ontology);
        } else {
            ConceptMetadataEntity concept = conceptMetadataRepository.findByConceptIri(commentCreateModel.getConceptIRI())
                    .orElseThrow(() -> new ConceptNotFoundException(
                            "Pojem s IRI " + commentCreateModel.getConceptIRI() + " nebyl nalezen."));
            commentEntity.setConceptMetadata(concept);
        }

        return commentMapper.toDto(commentRepository.save(commentEntity));
    }

    @Override
    @Transactional
    public void deleteComment(Long commentId) {
        log.info("Deleting comment with ID: {}", commentId);

        CommentEntity comment = commentRepository.findById(commentId)
                .orElseThrow(() -> new CommentNotFoundException("Komentář s ID " + commentId + " nebyl nalezen"));
        ConceptMetadataEntity concept = comment.getConceptMetadata();
        OntologyMetadataEntity ontology = comment.getOntologyMetadata();
        String graphName = concept != null ? concept.getGraphName() : ontology != null ? ontology.getGraphName() : null;
        deleteAuditWriter.comment(commentId, graphName, concept != null ? concept.getConceptIri() : null);

        commentRepository.deleteById(commentId);
        log.info("Successfully deleted comment {}", commentId);
    }

    private void validateInput(CommentCreateModel commentCreateModel, String userId) {
        if (commentCreateModel == null) {
            throw new CommentException("Data pro vytvoření komentáře jsou prázdná");
        }

        if (userId == null || userId.trim().isEmpty()) {
            throw new CommentException("ID uživatele je povinné");
        }

        if (commentCreateModel.getComment() == null || commentCreateModel.getComment().trim().isEmpty()) {
            throw new CommentException("Text komentáře je povinný");
        }

        String comment = commentCreateModel.getComment();
        if (comment.codePointCount(0, comment.length()) > MAX_COMMENT_LENGTH) {
            throw new CommentException("Text komentáře může mít nejvýše " + MAX_COMMENT_LENGTH + " znaků");
        }

        boolean hasOntologyIRI = commentCreateModel.getOntologyIRI() != null && !commentCreateModel.getOntologyIRI().isEmpty();
        boolean hasConceptIRI = commentCreateModel.getConceptIRI() != null && !commentCreateModel.getConceptIRI().isEmpty();

        if (hasOntologyIRI && hasConceptIRI) {
            throw new CommentException("Komentář může být přiřazen buď ke slovníku nebo k pojmu, ne k oběma");
        }

        if (!hasOntologyIRI && !hasConceptIRI) {
            throw new CommentException("Předmět komentáře (slovník nebo pojem) musí být specifikován");
        }
    }
}
